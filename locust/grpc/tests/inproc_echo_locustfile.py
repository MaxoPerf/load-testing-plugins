"""A gRPC echo server and its users in one ``locust`` process, for when no server is at hand.

Needs ``echo_pb2.py`` and ``echo_pb2_grpc.py`` (from echo.proto) on the import path.
Four things make this work under gevent: the plugin is imported before any gRPC object exists,
the hub's thread pool is enlarged (good for about 20 users), handlers sleep with
``gevent.sleep``, and the server is stopped and waited for on quit.
"""

from maxoperf_locust_grpc import GrpcUser  # isort: skip  (first: enables gevent in grpc)

from concurrent import futures

import gevent
import grpc
from locust import constant, events, task

import echo_pb2
import echo_pb2_grpc


class Echo(echo_pb2_grpc.EchoServicer):
    def Unary(self, request, context):
        gevent.sleep(0.01)
        return echo_pb2.EchoReply(message=request.message)

    def ServerStream(self, request, context):
        for index in range(request.count):
            gevent.sleep(0.01)
            yield echo_pb2.EchoReply(message=request.message, index=index)

    def ClientStream(self, request_iterator, context):
        return echo_pb2.EchoReply(message="".join(r.message for r in request_iterator))

    def BidiStream(self, request_iterator, context):
        for index, request in enumerate(request_iterator):
            yield echo_pb2.EchoReply(message=request.message, index=index)


gevent.get_hub().threadpool.maxsize = 100
server = grpc.server(futures.ThreadPoolExecutor(max_workers=100))
echo_pb2_grpc.add_EchoServicer_to_server(Echo(), server)
port = server.add_insecure_port("127.0.0.1:0")
server.start()


@events.quitting.add_listener
def stop_server(**_):
    # Without wait() the server thread outlives the interpreter's thread pools.
    server.stop(0).wait(5)


class EchoUser(GrpcUser):
    host = f"127.0.0.1:{port}"
    stub_class = echo_pb2_grpc.EchoStub
    wait_time = constant(0.05)

    @task
    def calls(self):
        request = echo_pb2.EchoRequest
        self.stub.Unary(request(message="a"))
        list(self.stub.ServerStream(request(count=3)))
        self.stub.ClientStream(iter([request(message="a"), request(message="b")]))
        list(self.stub.BidiStream(iter([request(message="a"), request(message="b")])))
