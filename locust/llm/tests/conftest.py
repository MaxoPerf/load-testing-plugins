from gevent import monkey

monkey.patch_all()

import json  # noqa: E402
from pathlib import Path  # noqa: E402

import gevent  # noqa: E402
import pytest  # noqa: E402
from gevent.server import StreamServer  # noqa: E402
from locust import User  # noqa: E402
from locust.env import Environment  # noqa: E402

PROVIDERS = ("openai", "anthropic")
FIXTURE_MODELS = (
    "mock-ok",
    "mock-no-usage",
    "mock-no-tokens",
    "mock-truncated",
    "mock-error-event",
    "mock-reasoning",
    "mock-tool-call",
)
FIXTURES = Path(__file__).resolve().parents[3] / "specs" / "fixtures" / "llm"


def fixture(provider, model):
    body = (FIXTURES / provider / f"{model}.sse").read_bytes()
    return body, json.loads((FIXTURES / provider / f"{model}.json").read_text())


def summary(result):
    """The part of a result the shared fixtures describe."""
    return {
        "status": result.status_code,
        "ok": result.ok,
        "errorCode": result.error_code,
        "inputTokens": result.input_tokens,
        "outputTokens": result.output_tokens,
        "content": result.content,
    }


@pytest.fixture
def events():
    """A Locust user plus the list of request events it fired."""
    env = Environment(user_classes=[])
    fired = []
    env.events.request.add_listener(lambda **kw: fired.append(kw))

    class Dummy(User):
        host = None

    user = Dummy(env)
    user.fired = fired
    return user


class Server:
    """Raw HTTP server: full control over chunking, timing and connection close."""

    def __init__(self):
        self.requests = []  # (request line, headers, body, peer port)
        self.status = "200 OK"
        self.headers = {}
        self.parts = [b"data: [DONE]\n\n"]
        self.delay = 0
        self.cut_delay = 0  # pause between the last part and closing ("cut" and "close")
        self.mode = "chunked"  # chunked | close | cut | silent
        self._server = StreamServer(("127.0.0.1", 0), self._handle)
        self._server.start()
        self.url = f"http://127.0.0.1:{self._server.server_port}"

    def _handle(self, sock, address):
        reader = sock.makefile("rb")
        while True:
            line = reader.readline()
            if not line:
                return
            headers = {}
            while (header := reader.readline()) not in (b"\r\n", b""):
                key, _, value = header.decode("latin-1").partition(":")
                headers[key.strip().lower()] = value.strip()
            body = reader.read(int(headers.get("content-length", 0)))
            self.requests.append((line.decode().strip(), headers, body, address[1]))
            if self.mode == "silent":
                gevent.sleep(30)
                return
            chunked = self.mode != "close"
            head = [f"HTTP/1.1 {self.status}", "Content-Type: text/event-stream"]
            head += [f"{k}: {v}" for k, v in self.headers.items()]
            head.append("Transfer-Encoding: chunked" if chunked else "Connection: close")
            sock.sendall(("\r\n".join(head) + "\r\n\r\n").encode())
            for i, part in enumerate(self.parts):
                if i:
                    gevent.sleep(self.delay)
                sock.sendall(b"%x\r\n%s\r\n" % (len(part), part) if chunked else part)
            if self.mode != "chunked":
                gevent.sleep(self.cut_delay)
                reader.close()
                sock.close()
                return
            sock.sendall(b"0\r\n\r\n")

    def stop(self):
        self._server.stop(timeout=0)


@pytest.fixture
def server():
    servers = []

    def make():
        servers.append(Server())
        return servers[-1]

    yield make
    for s in servers:
        s.stop()
