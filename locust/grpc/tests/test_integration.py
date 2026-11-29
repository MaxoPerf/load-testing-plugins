"""Against the real testkit gRPC server (scripts/lib.sh), over the network, under gevent."""

import csv
import os
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path

import gevent
import grpc
import pytest
from locust import constant, task
from locust.env import Environment
from locust.exception import StopUser

from conftest import PLUGIN, STUBS, Recorder, cert, target, user_class

import echo_pb2

Request = echo_pb2.EchoRequest
METHODS = [f"/testkit.Echo/{rpc}" for rpc in ("Unary", "ServerStream", "ClientStream", "BidiStream")]
SECRET = "Bearer s3cret-token"


def requests(*messages, **fields):
    return iter([Request(message=m, **fields) for m in messages])


def unary_code(user, request=None, **kwargs):
    with pytest.raises(grpc.RpcError) as error:
        user.stub.Unary(request or Request(), **kwargs)
    return error.value.code().name


def test_four_call_types_record_one_sample_each(make_user, recorder):
    stub = make_user(host=target("GRPC")).stub
    assert stub.Unary(Request(message="hi")).message == "hi"
    assert [r.index for r in stub.ServerStream(Request(count=3))] == [0, 1, 2]
    assert stub.ClientStream(requests("a", "b")).message == "ab"
    assert [r.message for r in stub.BidiStream(requests("a", "b"))] == ["a", "b"]
    gevent.sleep(0.2)
    assert recorder.names() == METHODS
    assert recorder.failures() == []


def test_with_call_and_futures_record_once(make_user, recorder):
    stub = make_user(host=target("GRPC")).stub
    reply, call = stub.Unary.with_call(Request(message="a"))
    assert reply.message == "a" and call.code() is grpc.StatusCode.OK
    reply, call = stub.ClientStream.with_call(requests("b"))
    assert reply.message == "b"
    assert stub.Unary.future(Request(message="c")).result(5).message == "c"
    assert stub.ClientStream.future(requests("d")).result(5).message == "d"
    gevent.sleep(0.2)
    assert recorder.names() == [METHODS[0], METHODS[2], METHODS[0], METHODS[2]]
    assert recorder.failures() == []
    assert all(e["response_length"] > 0 for e in recorder.events)


def connections_to(port):
    count = 0
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        for line in Path(table).read_text().splitlines()[1:]:
            fields = line.split()
            count += fields[2].endswith(f":{port:04X}") and fields[3] == "01"
    return count


def test_users_run_concurrently_on_their_own_connections(make_user, recorder):
    users = [make_user(host=target("GRPC")) for _ in range(50)]
    ticks = []

    def tick():
        while True:
            ticks.append(1)
            gevent.sleep(0.05)

    port = int(os.environ["TESTKIT_GRPC_PORT"])
    before = connections_to(port)
    ticker = gevent.spawn(tick)
    start = time.monotonic()
    calls = [gevent.spawn(u.stub.Unary, Request(delay_ms=500)) for u in users]
    gevent.joinall(calls, raise_error=True)
    elapsed = time.monotonic() - start
    ticker.kill()

    assert elapsed < 3
    assert len(ticks) >= 5
    assert connections_to(port) - before >= 50
    assert len(recorder.events) == 50 and recorder.failures() == []


def test_tls_and_mtls(make_user, recorder, tmp_path):
    tls, mtls = target("GRPC_TLS"), target("GRPC_MTLS")
    client = {"client_cert": cert("client.pem"), "client_key": cert("client.key")}
    ca = cert("ca.pem")
    for attrs in ({"host": tls, "ca_cert": ca}, {"host": mtls, "ca_cert": ca, **client}):
        assert make_user(**attrs).stub.Unary(Request(message="s")).message == "s"

    assert unary_code(make_user(host=mtls, ca_cert=ca), timeout=5) == "UNAVAILABLE"

    other_ca = tmp_path / "other-ca.pem"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=other",
         "-keyout", str(tmp_path / "other.key"), "-out", str(other_ca)],
        check=True, capture_output=True,
    )
    assert unary_code(make_user(host=tls, ca_cert=str(other_ca)), timeout=5) == "UNAVAILABLE"
    # secure=True uses the system roots, which do not know the testkit CA.
    assert unary_code(make_user(host=tls, secure=True), timeout=5) == "UNAVAILABLE"
    assert recorder.failures() == ["UNAVAILABLE"] * 3


def test_metadata_reaches_the_server(make_user, recorder):
    stub = make_user(host=target("GRPC"), metadata=(("authorization", SECRET),)).stub
    assert stub.Unary(Request()).auth == SECRET
    assert stub.Unary(Request(), metadata=(("x-id", "1"),)).auth == SECRET
    assert stub.Unary(Request(), metadata=(("authorization", "per-call"),)).auth == "per-call"
    assert [r.auth for r in stub.BidiStream(requests("a"))] == [SECRET]
    gevent.sleep(0.2)
    assert "s3cret" not in repr(recorder.events)


def test_deadline_and_status(make_user, recorder):
    user = make_user(host=target("GRPC"))
    assert unary_code(user, Request(delay_ms=2000), timeout=0.3) == "DEADLINE_EXCEEDED"
    with pytest.raises(grpc.RpcError) as error:
        list(user.stub.ServerStream(Request(count=3, delay_ms=2000), timeout=0.3))
    assert error.value.code() is grpc.StatusCode.DEADLINE_EXCEEDED
    assert unary_code(make_user(host=target("GRPC"), deadline=0.3), Request(delay_ms=2000)) == "DEADLINE_EXCEEDED"
    assert unary_code(user, Request(fail_code=7)) == "PERMISSION_DENIED"
    gevent.sleep(0.2)
    assert recorder.failures() == ["DEADLINE_EXCEEDED"] * 3 + ["PERMISSION_DENIED"]
    assert "mock failure" not in repr(recorder.events)


def test_unreachable_server(make_user, recorder):
    assert unary_code(make_user(host="localhost:1"), timeout=5) == "UNAVAILABLE"
    assert recorder.failures() == ["UNAVAILABLE"]


def test_cancel_by_the_script_records_no_sample(make_user, recorder):
    stub = make_user(host=target("GRPC")).stub
    stream = stub.ServerStream(Request(count=100, delay_ms=100))
    next(stream)
    assert stream.cancel()
    future = stub.Unary.future(Request(delay_ms=2000))
    gevent.sleep(0.1)
    assert future.cancel()
    gevent.sleep(0.3)
    assert recorder.events == []


def test_cancelled_by_the_server_or_cancel_after_the_end_still_records(make_user, recorder):
    user = make_user(host=target("GRPC"))
    assert unary_code(user, Request(fail_code=1)) == "CANCELLED"
    future = user.stub.Unary.future(Request(message="a"))
    future.result(5)
    future.cancel()
    gevent.sleep(0.2)
    assert recorder.failures() == ["CANCELLED"] and len(recorder.events) == 2


def endless_requests():
    while True:
        yield Request(message="a")
        gevent.sleep(0.1)


def mid_server_stream(user):
    for _ in user.stub.ServerStream(Request(count=1000, delay_ms=100)):
        pass


def mid_bidi_stream(user):
    for _ in user.stub.BidiStream(endless_requests()):
        pass


def mid_client_stream(user):
    user.stub.ClientStream(endless_requests())


def mid_unary(user):
    user.stub.Unary(Request(delay_ms=5000))


def mid_unconsumed(user):
    user.pending = (
        user.stub.ServerStream(Request(count=1000, delay_ms=100)),
        user.stub.Unary.future(Request(delay_ms=5000)),
    )
    gevent.sleep(60)


def run_users(function, count=2, listener=None):
    env = Environment(user_classes=[])
    recorder = Recorder(env)
    if listener:
        env.events.request.add_listener(listener)
    env.user_classes = [user_class(host=target("GRPC"), wait_time=constant(0), tasks=[task(function)])]
    runner = env.create_local_runner()
    runner.start(count, spawn_rate=count)
    gevent.sleep(1)
    return runner, recorder


@pytest.mark.parametrize(
    "function", [mid_server_stream, mid_bidi_stream, mid_client_stream, mid_unary, mid_unconsumed]
)
def test_stopping_users_records_no_failures(function):
    runner, recorder = run_users(function)
    assert runner.user_count == 2 and recorder.events == []
    runner.stop()
    gevent.sleep(0.5)
    assert recorder.events == []
    runner.quit()


def one_unary(user):
    user.stub.Unary(Request())


def one_server_stream(user):
    list(user.stub.ServerStream(Request(count=2)))


def one_future(user):
    user.stub.Unary.future(Request()).result()


@pytest.mark.parametrize("function", [one_unary, one_server_stream, one_future])
def test_stop_user_raised_by_a_listener_ends_the_user(function):
    def listener(**_):
        raise StopUser()

    runner, recorder = run_users(function, listener=listener)
    assert runner.user_count == 0
    # A stream's status can arrive after the user already started its next call.
    assert 2 <= len(recorder.events) <= 4 and recorder.failures() == []
    runner.quit()


# real locust processes
LOCUSTFILE = """
from maxoperf_locust_grpc import GrpcUser
from locust import constant, task
import grpc
import echo_pb2, echo_pb2_grpc

Request = echo_pb2.EchoRequest


class EchoUser(GrpcUser):
    stub_class = echo_pb2_grpc.EchoStub
    metadata = (("authorization", "%s"),)
    wait_time = constant(0.05)

    @task
    def calls(self):
        self.stub.Unary(Request(message="a"))
        list(self.stub.ServerStream(Request(count=2)))
        self.stub.ClientStream(iter([Request(message="a")]))
        list(self.stub.BidiStream(iter([Request(message="a")])))
        try:
            self.stub.Unary(Request(fail_code=7))
        except grpc.RpcError:
            pass


class SlowUser(GrpcUser):
    stub_class = echo_pb2_grpc.EchoStub

    @task
    def cut_off_by_the_test_stop(self):
        list(self.stub.ServerStream(Request(count=1000, delay_ms=200)))
""" % SECRET


def locust(locustfile, prefix, *args, python=sys.executable, stubs=STUBS):
    path = os.pathsep.join(filter(None, [str(stubs), os.environ.get("PYTHONPATH")]))
    return subprocess.run(
        [python, "-m", "locust", "-f", str(locustfile), "--headless", "--csv", str(prefix), *args],
        env={**os.environ, "PYTHONPATH": path},
        capture_output=True, text=True, timeout=90,
    )


def rows(prefix, table):
    with open(f"{prefix}_{table}.csv", newline="") as handle:
        return list(csv.DictReader(handle))


def methods_with_requests(prefix):
    return {r["Name"] for r in rows(prefix, "stats") if r["Type"] == "grpc" and int(r["Request Count"])}


@pytest.mark.parametrize("extra", [(), ("--processes", "2")], ids=["single", "processes"])
def test_headless_run(tmp_path, extra):
    locustfile = tmp_path / "locustfile.py"
    locustfile.write_text(LOCUSTFILE)
    prefix = tmp_path / "run"
    done = locust(locustfile, prefix, "--host", target("GRPC"), "-u", "4", "-r", "4", "-t", "5s", *extra)
    output = done.stdout + done.stderr
    assert done.returncode == 1, output  # Locust's exit code for failed requests
    assert methods_with_requests(prefix) == set(METHODS), output
    failures = rows(prefix, "failures")
    assert [(f["Name"], f["Error"]) for f in failures] == [(METHODS[0], "GrpcError('PERMISSION_DENIED')")]
    assert "Traceback" not in output
    written = output + "".join(p.read_text() for p in tmp_path.glob("*.csv"))
    assert "s3cret" not in written and "mock failure" not in written


def test_echo_server_inside_the_locust_process(tmp_path):
    prefix = tmp_path / "run"
    done = locust(PLUGIN / "tests" / "inproc_echo_locustfile.py", prefix, "-u", "20", "-r", "20", "-t", "8s")
    output = done.stdout + done.stderr
    assert done.returncode == 0, output
    assert methods_with_requests(prefix) == set(METHODS), output
    assert all(r["Failure Count"] == "0" for r in rows(prefix, "stats"))
    assert rows(prefix, "failures") == []
    assert "RuntimeError" not in output and "Traceback" not in output, output


def test_built_wheel_runs_the_example(tmp_path):
    (wheel,) = Path(os.environ["WHEEL_DIR"]).glob("*.whl")
    names = zipfile.ZipFile(wheel).namelist()
    assert "maxoperf_locust_grpc-0.1.0.dist-info/licenses/LICENSE" in names
    assert [n for n in names if ".dist-info/" not in n] == ["maxoperf_locust_grpc/__init__.py"]

    venv = tmp_path / "venv"
    subprocess.run([sys.executable, "-m", "venv", str(venv)], check=True)
    python = str(venv / "bin" / "python")
    subprocess.run([python, "-m", "pip", "install", "-q", str(wheel), "grpcio-tools"], check=True, timeout=100)
    example = tmp_path / "example"
    shutil.copytree(PLUGIN / "examples", example)
    subprocess.run(["sh", str(example / "generate.sh")], check=True, env={**os.environ, "PYTHON": python})
    prefix = tmp_path / "run"
    env_path = os.environ.pop("PYTHONPATH", None)  # the wheel, not the source tree
    try:
        done = locust(
            example / "locustfile.py", prefix, "--host", target("GRPC"), "-u", "2", "-r", "2", "-t", "5s",
            python=python, stubs=example,
        )
    finally:
        if env_path is not None:
            os.environ["PYTHONPATH"] = env_path
    assert done.returncode == 0, done.stdout + done.stderr
    assert methods_with_requests(prefix) == set(METHODS)
