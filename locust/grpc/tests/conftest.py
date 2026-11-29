import locust  # noqa: F401  first: monkey-patches

import os
import sys
import tempfile
from pathlib import Path

import pytest
from grpc_tools import protoc
from locust.env import Environment

from maxoperf_locust_grpc import GrpcUser

PLUGIN = Path(__file__).resolve().parents[1]
PROTO_DIR = PLUGIN.parents[1] / "specs"

STUBS = tempfile.mkdtemp(prefix="echo-stubs-")
assert protoc.main(
    ["protoc", f"-I{PROTO_DIR}", f"--python_out={STUBS}", f"--grpc_python_out={STUBS}", "echo.proto"]
) == 0
sys.path.insert(0, STUBS)

import echo_pb2  # noqa: E402
import echo_pb2_grpc  # noqa: E402


def target(name):
    """host:port of a testkit gRPC listener: GRPC, GRPC_TLS or GRPC_MTLS."""
    return f"localhost:{os.environ[f'TESTKIT_{name}_PORT']}"


def cert(name):
    return os.path.join(os.environ["TESTKIT_CERT_DIR"], name)


def user_class(**attrs):
    attrs.setdefault("host", "localhost:1")
    attrs.setdefault("stub_class", echo_pb2_grpc.EchoStub)
    return type("EchoUser", (GrpcUser,), attrs)


class Recorder:
    def __init__(self, env):
        self.events = []
        env.events.request.add_listener(lambda **kw: self.events.append(kw))

    def failures(self):
        return [str(e["exception"]) for e in self.events if e["exception"]]

    def names(self):
        return [e["name"] for e in self.events]


@pytest.fixture
def env():
    return Environment(user_classes=[])


@pytest.fixture
def recorder(env):
    return Recorder(env)


@pytest.fixture
def make_user(env):
    users = []

    def make(**attrs):
        users.append(user_class(**attrs)(env))
        return users[-1]

    yield make
    for user in users:
        user.on_stop()
