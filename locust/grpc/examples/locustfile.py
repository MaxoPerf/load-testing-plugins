"""gRPC load test of the echo service.

    sh examples/generate.sh
    locust -f examples/locustfile.py --host localhost:50051 --headless -u 5 -t 1m

generate.sh writes echo_pb2.py and echo_pb2_grpc.py next to this file.
"""

from maxoperf_locust_grpc import GrpcUser  # before any gRPC channel is created

from locust import constant, task

import echo_pb2
import echo_pb2_grpc


class EchoUser(GrpcUser):
    stub_class = echo_pb2_grpc.EchoStub
    wait_time = constant(1)

    @task
    def calls(self):
        self.stub.Unary(echo_pb2.EchoRequest(message="hi"))
        for _reply in self.stub.ServerStream(echo_pb2.EchoRequest(count=3), timeout=5):
            pass
        self.stub.ClientStream(echo_pb2.EchoRequest(message=m) for m in "ab")
        list(self.stub.BidiStream(iter([echo_pb2.EchoRequest(message="a")])))
