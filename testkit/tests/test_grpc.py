import json
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

import grpc
import pytest
from cryptography.hazmat.primitives import serialization

from testkit import certs, grpc_echo
from testkit.grpc_echo import echo_pb2 as pb
from testkit.grpc_echo import echo_pb2_grpc as pbg


@pytest.fixture(scope="module")
def echo(tmp_path_factory):
    cert_dir = tmp_path_factory.mktemp("certs")
    certs.generate(cert_dir)
    server, ports = grpc_echo.serve("127.0.0.1", 0, 0, 0, cert_dir)
    yield ports, cert_dir
    server.stop(0)


def stub(port):
    return pbg.EchoStub(grpc.insecure_channel(f"localhost:{port}"))


def test_unary_auth_and_delay(echo):
    client = stub(echo[0][0])
    start = time.monotonic()
    reply = client.Unary(pb.EchoRequest(message="hi", delay_ms=150),
                         metadata=[("authorization", "Bearer t")], timeout=5)
    assert (reply.message, reply.index, reply.auth) == ("hi", 0, "Bearer t")
    assert time.monotonic() - start >= 0.15
    with pytest.raises(grpc.RpcError) as error:
        client.Unary(pb.EchoRequest(delay_ms=500), timeout=0.1)
    assert error.value.code() == grpc.StatusCode.DEADLINE_EXCEEDED


def test_server_stream(echo):
    replies = list(stub(echo[0][0]).ServerStream(pb.EchoRequest(message="x", count=3), timeout=5))
    assert [(r.message, r.index) for r in replies] == [("x", 0), ("x", 1), ("x", 2)]


def test_client_stream(echo):
    reply = stub(echo[0][0]).ClientStream(iter([pb.EchoRequest(message=m) for m in "abc"]), timeout=5)
    assert reply.message == "abc"


def test_bidi_stream(echo):
    replies = list(stub(echo[0][0]).BidiStream(iter([pb.EchoRequest(message=m) for m in "ab"]), timeout=5))
    assert [(r.message, r.index) for r in replies] == [("a", 0), ("b", 1)]


@pytest.mark.parametrize("rpc", ["Unary", "ServerStream", "ClientStream", "BidiStream"])
def test_fail_code(echo, rpc):
    client = stub(echo[0][0])
    request = pb.EchoRequest(fail_code=7, count=2)
    with pytest.raises(grpc.RpcError) as error:
        result = getattr(client, rpc)(iter([request]) if rpc in ("ClientStream", "BidiStream") else request,
                                      timeout=5)
        if rpc.endswith(("ServerStream", "BidiStream")):
            list(result)
    assert error.value.code() == grpc.StatusCode.PERMISSION_DENIED


def secure_call(port, cert_dir, with_client_cert):
    kwargs = {"root_certificates": (cert_dir / "ca.pem").read_bytes()}
    if with_client_cert:
        kwargs["private_key"] = (cert_dir / "client.key").read_bytes()
        kwargs["certificate_chain"] = (cert_dir / "client.pem").read_bytes()
    with grpc.secure_channel(f"localhost:{port}", grpc.ssl_channel_credentials(**kwargs)) as channel:
        return pbg.EchoStub(channel).Unary(pb.EchoRequest(message="s"), timeout=5).message


def test_tls_and_mtls(echo):
    (_, tls, mtls), cert_dir = echo
    assert secure_call(tls, cert_dir, False) == "s"
    assert secure_call(mtls, cert_dir, True) == "s"
    with pytest.raises(grpc.RpcError) as error:
        secure_call(mtls, cert_dir, False)
    assert error.value.code() == grpc.StatusCode.UNAVAILABLE


def test_keys_are_unencrypted_pkcs8_and_readable(echo):
    cert_dir = echo[1]
    for name in ("client.key", "server.key"):
        pem = (cert_dir / name).read_bytes()
        assert pem.splitlines()[0].endswith(b"BEGIN PRIVATE KEY-----")
        serialization.load_pem_private_key(pem, password=None)
        assert (cert_dir / name).stat().st_mode & 0o444 == 0o444


def test_cli_prints_ready_line_and_serves(tmp_path):
    flags = ["--http-port", "0", "--grpc-port", "0", "--grpc-tls-port", "0", "--grpc-mtls-port", "0",
             "--cert-dir", str(tmp_path)]
    process = subprocess.Popen([sys.executable, "-m", "testkit", *flags],
                               cwd=Path(__file__).parents[1], stdout=subprocess.PIPE)
    try:
        ready = json.loads(process.stdout.readline())
        assert ready["ready"] is True and ready["certDir"] == str(tmp_path)
        assert stub(ready["grpcPort"]).Unary(pb.EchoRequest(message="m"), timeout=5).message == "m"
        url = f"http://localhost:{ready['httpPort']}/oauth/stats"
        assert json.load(urllib.request.urlopen(url, timeout=5)) == {"tokenRequests": {}}
        assert {p.name for p in tmp_path.iterdir()} == {
            "ca.pem", "client.pem", "client.key", "server.pem", "server.key"}
        process.terminate()
        assert process.wait(timeout=10) == 0
    finally:
        process.kill()
