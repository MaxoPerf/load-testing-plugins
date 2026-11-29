"""gRPC echo service from specs/echo.proto. Behaviour: specs/grpc.md."""

import sys
import time
from concurrent import futures
from pathlib import Path

import grpc

_HERE = Path(__file__).resolve().parent
# The image copies echo.proto next to this file; a source checkout reads specs/.
sys.path.append(str(_HERE if (_HERE / "echo.proto").exists() else _HERE.parents[1] / "specs"))
echo_pb2, echo_pb2_grpc = grpc.protos_and_services("echo.proto")

_CODES = {code.value[0]: code for code in grpc.StatusCode}


def _check(request, context):
    """Apply delay_ms, then end the call if fail_code is set."""
    if request.delay_ms > 0:
        time.sleep(request.delay_ms / 1000)
    if request.fail_code:
        context.abort(_CODES.get(request.fail_code, grpc.StatusCode.INVALID_ARGUMENT), "mock failure")


def _reply(message, index, context):
    auth = dict(context.invocation_metadata()).get("authorization", "")
    return echo_pb2.EchoReply(message=message, index=index, auth=auth)


class Echo(echo_pb2_grpc.EchoServicer):
    def Unary(self, request, context):
        _check(request, context)
        return _reply(request.message, 0, context)

    def ServerStream(self, request, context):
        if request.fail_code:
            _check(request, context)
        for index in range(request.count):
            _check(request, context)
            yield _reply(request.message, index, context)

    def ClientStream(self, request_iterator, context):
        messages, delay_ms = [], 0
        for request in request_iterator:
            if request.fail_code:
                _check(request, context)
            messages.append(request.message)
            delay_ms = request.delay_ms
        time.sleep(max(delay_ms, 0) / 1000)
        return _reply("".join(messages), 0, context)

    def BidiStream(self, request_iterator, context):
        for index, request in enumerate(request_iterator):
            _check(request, context)
            yield _reply(request.message, index, context)


def serve(host, plain_port, tls_port, mtls_port, cert_dir):
    """Start the server; return (server, (plain, tls, mtls) bound ports)."""
    certs = Path(cert_dir)
    pair = [((certs / "server.key").read_bytes(), (certs / "server.pem").read_bytes())]
    server = grpc.server(futures.ThreadPoolExecutor(max_workers=64),
                         options=[("grpc.so_reuseport", 0)])
    echo_pb2_grpc.add_EchoServicer_to_server(Echo(), server)
    ports = (
        server.add_insecure_port(f"{host}:{plain_port}"),
        server.add_secure_port(f"{host}:{tls_port}", grpc.ssl_server_credentials(pair)),
        server.add_secure_port(f"{host}:{mtls_port}", grpc.ssl_server_credentials(
            pair, root_certificates=(certs / "ca.pem").read_bytes(), require_client_auth=True)),
    )
    if not all(ports):
        raise OSError(f"cannot bind gRPC ports on {host}: {ports}")
    server.start()
    return server, ports
