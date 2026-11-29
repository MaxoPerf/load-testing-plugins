import http.client
import json
import logging
import os
import socket
from pathlib import Path
from unittest import mock

import jsonschema
import pytest
import yaml

import maxoperf_locust_live_control as mlc
from maxoperf_locust_live_control import _http

SPECS = Path(os.environ.get("SPECS_DIR") or Path(__file__).resolve().parents[3] / "specs")
OPENAPI = yaml.safe_load((SPECS / "schemas" / "live-control.openapi.yaml").read_text())
STATE_FILE_SCHEMA = json.loads((SPECS / "schemas" / "runtime-state.schema.json").read_text())

DEFAULT_DOC = {
    "revision": 0,
    "updatedAtUnixMs": None,
    "properties": {},
    "virtualUsers": None,
    "throughputRps": None,
    "paused": False,
    "files": [],
}


def validate(name, instance):
    jsonschema.validate(instance, OPENAPI["components"]["schemas"][name])


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def listening(port):
    with socket.socket() as sock:
        return sock.connect_ex(("127.0.0.1", port)) == 0


class Client:
    def __init__(self, directory, token=None):
        self.directory = directory
        self.port = free_port()
        env = {"MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(self.port)}
        if token:
            env["MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN"] = token
        self.server = _http.start_endpoint(str(directory), env)
        assert self.server is not None

    def request(self, method="GET", path="/state", body=None, headers=None, host=True):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        headers = dict(headers or {})
        conn.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
        if host:
            headers.setdefault("Host", "127.0.0.1:%d" % self.port)
        if body is not None:
            headers.setdefault("Content-Length", str(len(body)))
        for key, value in headers.items():
            conn.putheader(key, value)
        conn.endheaders(body)
        response = conn.getresponse()
        data = json.loads(response.read())
        result = response.status, data, dict(response.getheaders())
        conn.close()
        validate("State" if response.status == 200 else "Error", data)
        assert not any(k.lower().startswith("access-control") for k in result[2])
        return result

    def patch(self, body, content_type="application/json", **headers):
        raw = body if isinstance(body, bytes) else json.dumps(body).encode()
        headers.setdefault("Content-Type", content_type)
        status, data, _ = self.request("PATCH", body=raw, headers=headers)
        return status, data

    def file(self):
        text = (self.directory / "runtime.json").read_text()
        doc = json.loads(text)
        jsonschema.validate(doc, STATE_FILE_SCHEMA)
        return doc


@pytest.fixture
def client(tmp_path):
    c = Client(tmp_path)
    yield c
    c.server.stop(timeout=1)


def write_state(directory, **doc):
    (directory / "runtime.json").write_text(json.dumps({**DEFAULT_DOC, **doc}))


def test_get_default_and_existing(client, tmp_path):
    assert client.request()[:2] == (200, DEFAULT_DOC)
    (tmp_path / "runtime.json").write_text('{"revi')
    assert client.request()[:2] == (200, DEFAULT_DOC)
    (tmp_path / "runtime.json").write_text('{"revision": Infinity}')
    assert client.request()[:2] == (200, DEFAULT_DOC)
    write_state(tmp_path, revision=3, virtualUsers=5, files=["a.csv"])
    assert client.request()[1] == {**DEFAULT_DOC, "revision": 3, "virtualUsers": 5, "files": ["a.csv"]}


@pytest.mark.parametrize(
    "field,bad",
    [
        ("updatedAtUnixMs", ["x", True, 1.5e400]),
        ("properties", ["x", [], None]),
        ("virtualUsers", ["5", True, -1, 1.5, 1000001, float("nan")]),
        ("throughputRps", ["1", False, -0.5, float("inf")]),
        ("paused", ["true", 1, None]),
        ("files", ["a.csv", None]),
    ],
)
def test_get_and_patch_return_a_normalized_document(client, tmp_path, field, bad):
    for value in bad:
        (tmp_path / "runtime.json").write_text(json.dumps({"revision": 2, field: value, "extra": 1}))
        doc = client.request()[1]
        assert doc == {**DEFAULT_DOC, "revision": 2, "extra": 1}, value
        status, doc = client.patch({})
        assert (status, doc[field]) == (200, DEFAULT_DOC[field] if field != "updatedAtUnixMs"
                                       else doc["updatedAtUnixMs"]), value
        client.file()  # valid against the state file schema


def test_normalization_keeps_what_is_usable(client, tmp_path):
    (tmp_path / "runtime.json").write_text(
        '{"revision": 3.0, "virtualUsers": 5.0, "throughputRps": 2, "updatedAtUnixMs": 7.0,'
        ' "properties": {"a": "1", "n": 5, "gone": null}, "files": ["a.csv", 1]}'
    )
    doc = client.request()[1]
    assert doc == {**DEFAULT_DOC, "revision": 3, "virtualUsers": 5, "throughputRps": 2,
                   "updatedAtUnixMs": 7, "properties": {"a": "1"}, "files": ["a.csv"]}
    assert type(doc["revision"]) is type(doc["virtualUsers"]) is int


@pytest.mark.parametrize("revision", [None, '"3"', "true", "2.5", "-4", "Infinity", "NaN"])
def test_unusable_fields_of_a_hand_written_file_read_as_their_defaults(client, tmp_path, revision):
    head = "" if revision is None else '"revision": %s, ' % revision
    (tmp_path / "runtime.json").write_text(
        "{" + head + '"updatedAtUnixMs": -1, "properties": {"keep": "1", "n": 5, "b": true,'
        ' "o": {}, "z": null}, "virtualUsers": 7, "throughputRps": -2, "paused": "yes",'
        ' "files": "a.csv", "extra": [1]}'
    )
    expected = {**DEFAULT_DOC, "properties": {"keep": "1"}, "virtualUsers": 7, "extra": [1]}
    assert client.request()[1] == expected
    status, doc = client.patch({})
    assert status == 200
    assert doc == {**expected, "revision": doc["revision"], "updatedAtUnixMs": doc["updatedAtUnixMs"]}
    assert client.file() == doc
    (tmp_path / "runtime.json").write_text('{"revision": 4, "updatedAtUnixMs": 1.5}')
    assert client.request()[1] == {**DEFAULT_DOC, "revision": 4}


def test_token_is_trimmed_and_blank_means_none(tmp_path):
    for raw, header, expected in (("  t  \n", "Bearer t", 200), ("   ", None, 200)):
        c = Client(tmp_path, token=raw)
        try:
            headers = {"Authorization": header} if header else {}
            assert c.request(headers=headers)[0] == expected, raw
        finally:
            c.server.stop(timeout=1)
    port = free_port()
    env = {"MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(port), "MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN": " ",
           "MAXOPERF_LIVE_CONTROLS_HTTP_HOST": "0.0.0.0"}
    assert _http.start_endpoint(str(tmp_path), env) is None


def test_patch_merge(client, tmp_path):
    write_state(
        tmp_path, revision=3, properties={"keep": "1", "old": "2"}, files=["a.csv"], extra={"x": 1}
    )
    status, doc = client.patch(
        {"virtualUsers": 50.0, "properties": {"a": "1", "old": None}},
        content_type="application/json; charset=utf-8",
    )
    assert status == 200
    assert list(doc)[0] == "revision" and doc["revision"] == 4
    assert doc["virtualUsers"] == 50 and type(doc["virtualUsers"]) is int
    assert doc["properties"] == {"keep": "1", "a": "1"}
    assert doc["files"] == ["a.csv"] and doc["extra"] == {"x": 1}
    assert doc["updatedAtUnixMs"] > 1_700_000_000_000
    assert client.file() == doc
    assert (tmp_path / "runtime.json").read_text().startswith('{"revision": 4,')
    assert [n for n in os.listdir(tmp_path) if ".tmp-" in n] == []

    status, doc = client.patch({"virtualUsers": None, "throughputRps": 2.5, "paused": True})
    assert (status, doc["revision"], doc["virtualUsers"]) == (200, 5, None)
    assert (doc["throughputRps"], doc["paused"]) == (2.5, True)


def fake_runner(users):
    """A Mock with a population that follows start()."""
    runner = mock.Mock(state="running", environment=None, spawning_greenlet=None,
                       user_greenlets=[], user_count=users, target_user_count=users)
    runner.start.side_effect = lambda user_count, spawn_rate: runner.configure_mock(
        user_count=user_count, target_user_count=user_count)
    return runner


def test_the_controller_applies_a_patched_file(client, tmp_path):
    client.patch({"virtualUsers": 7, "properties": {"k": "v"}})
    runner = fake_runner(2)
    sink = {}
    controller = mlc.LocustControlGreenlet(
        runner, str(tmp_path / "runtime.json"), initial_user_count=2, mode="local",
        properties_sink=sink, spawn_seconds=1.0,
    )
    assert controller.poll_once()["status"] == "applied"
    runner.start.assert_called_once_with(user_count=7, spawn_rate=5.0)
    assert sink == {"k": "v"}


def test_revision_floor(client, tmp_path):
    assert client.patch({})[1]["revision"] == 1

    write_state(tmp_path, revision=7, virtualUsers=3)
    runner = fake_runner(1)
    runner.start.side_effect = RuntimeError("refused")
    controller = mlc.LocustControlGreenlet(
        runner, str(tmp_path / "runtime.json"), initial_user_count=1, mode="local",
        properties_sink={},
    )
    assert controller.poll_once()["status"] == "failed"
    assert controller.applied_revision() == 0

    (tmp_path / "runtime.json").unlink()
    status, doc = client.patch({"paused": True})
    assert doc == {**DEFAULT_DOC, "revision": 8, "paused": True, "updatedAtUnixMs": doc["updatedAtUnixMs"]}

    (tmp_path / "runtime.json").write_text("garbage")
    assert client.patch({})[1]["revision"] == 9  # the written 8 is remembered too


@pytest.mark.parametrize(
    "body",
    [
        b'{"nope": 1}',
        b'{"virtualUsers": true}',
        b'{"virtualUsers": 1.5}',
        b'{"virtualUsers": -1}',
        b'{"virtualUsers": 1000001}',
        b'{"virtualUsers": "5"}',
        b'{"virtualUsers": NaN}',
        b'{"virtualUsers": 1e400}',
        b'{"throughputRps": NaN}',
        b'{"throughputRps": 1e400}',
        b'{"throughputRps": -0.5}',
        b'{"throughputRps": false}',
        b'{"paused": 1}',
        b'{"paused": null}',
        b'{"properties": []}',
        b'{"properties": {"a": 1}}',
        b"[]",
        b"null",
        b"not json",
        b"\xff",
        b"[" * 60000,
        json.dumps({"properties": {"n%d" % i: "x" for i in range(100)}}).encode(),
    ],
)
def test_invalid_bodies(client, tmp_path, body):
    write_state(tmp_path, revision=2, properties={"a": "1"})
    before = (tmp_path / "runtime.json").read_bytes()
    status, data = client.patch(body)
    assert (status, data["error"]) == (400, "invalid_body")
    assert data["detail"]
    assert (tmp_path / "runtime.json").read_bytes() == before


def test_the_detail_never_echoes_the_value(client):
    status, data = client.patch({"properties": {"password": ["hunter2"]}})
    assert status == 400 and "hunter2" not in data["detail"]


def test_exactly_100_merged_properties_are_accepted(client, tmp_path):
    write_state(tmp_path, revision=1, properties={"a": "1"})
    status, doc = client.patch({"properties": {"n%d" % i: "x" for i in range(99)}})
    assert status == 200 and len(doc["properties"]) == 100


def test_protocol_errors(client):
    assert client.request(path="/nope")[:2] == (404, {"error": "not_found"})
    status, _, headers = client.request("PUT")
    assert status == 405 and headers["Allow"] == "GET, PATCH"
    assert client.patch(b"{}", content_type="text/plain")[0] == 415
    assert client.request("PATCH", body=b"{}")[0] == 415
    assert client.patch(b" " * 65537)[0] == 413
    assert client.patch(b"{}" + b" " * 65534)[0] == 200  # exactly 64 KiB

    # chunked: no declared length, so the limit applies to the bytes read
    conn = http.client.HTTPConnection("127.0.0.1", client.port, timeout=10)
    conn.request("PATCH", "/state", iter([b" " * 70000]), {"Content-Type": "application/json"},
                 encode_chunked=True)
    assert conn.getresponse().status == 413
    conn.close()


def test_write_failure_and_internal_error(client, tmp_path):
    # A directory where the file should be makes the atomic rename fail (works as root too).
    (tmp_path / "runtime.json").mkdir()
    assert client.patch({"paused": True}) == (500, {"error": "write_failed"})
    with mock.patch.object(_http, "current_document", side_effect=RuntimeError("boom")):
        assert client.request()[:2] == (500, {"error": "internal_error"})


def test_token_auth(tmp_path, caplog, capsys):
    caplog.set_level(logging.DEBUG)
    c = Client(tmp_path, token="s3cr3t-tök")
    good = "Bearer s3cr3t-tök".encode().decode("latin-1")
    try:
        status, data, headers = c.request()
        assert (status, data) == (401, {"error": "unauthorized"})
        assert headers["WWW-Authenticate"] == "Bearer"
        assert c.request(headers={"Authorization": "Bearer wrong"})[0] == 401
        assert c.request(headers={"Authorization": "Bearer \xe9\xff"})[0] == 401
        assert c.request(path="/nope")[0] == 401  # auth is checked first
        # with a token the Host header is not restricted
        assert c.request(headers={"Authorization": good, "Host": "evil.test"})[0] == 200
        # a malformed request must not make the server log the header
        with socket.create_connection(("127.0.0.1", c.port)) as sock:
            sock.sendall(b"GET /state HTTP/9.x\r\nAuthorization: " + good.encode("latin-1") + b"\r\n\r\n")
            sock.recv(1000)
    finally:
        c.server.stop(timeout=1)
    # gevent's own request and error logs go to stderr, not through logging: both must be off
    out, err = capsys.readouterr()
    assert err == ""
    assert "s3cr3t" not in caplog.text + out


def test_host_allow_list(client):
    for host in ("localhost", "LocalHost:99", "127.0.0.1", "[::1]", "[::1]:1"):
        assert client.request(headers={"Host": host})[0] == 200, host
    for host in ("evil.test", "localhost.evil.test", "127.0.0.2", "::1", ""):
        assert client.request(headers={"Host": host})[:2] == (403, {"error": "forbidden_host"}), host
    assert client.request(host=False)[0] == 403
    assert client.request(path="/nope", headers={"Host": "evil.test"})[0] == 403


def test_start_gating(tmp_path, caplog):
    start = lambda **env: _http.start_endpoint(  # noqa: E731
        str(tmp_path), {"MAXOPERF_LIVE_CONTROLS_HTTP_" + k: v for k, v in env.items()}
    )
    assert start() is None
    assert start(PORT="") is None
    assert caplog.records == []

    for bad in ("abc", "0", "65536", "-1", "8_0"):
        caplog.clear()
        assert start(PORT=bad) is None
        assert [r.levelname for r in caplog.records] == ["ERROR"], bad

    for host in ("0.0.0.0", "::", "example.test"):
        caplog.clear()
        port = free_port()
        assert start(PORT=str(port), HOST=host, TOKEN="") is None
        assert [r.levelname for r in caplog.records] == ["ERROR"], host
        assert not listening(port)

    port = free_port()
    server = start(PORT=str(port), HOST="0.0.0.0", TOKEN="t")
    assert server is not None and listening(port)
    caplog.clear()
    assert start(PORT=str(port), HOST="0.0.0.0", TOKEN="t") is None  # busy
    assert [r.levelname for r in caplog.records] == ["ERROR"]
    server.stop(timeout=1)

    for host in ("localhost", "::1"):
        server = start(PORT=str(free_port()), HOST=host)
        assert server is not None, host
        server.stop(timeout=1)


class _Event:
    def __init__(self):
        self.listeners = []

    def add_listener(self, fn):
        self.listeners.append(fn)


def environment(runner_class_name):
    runner = type(runner_class_name, (), {"target_user_count": 0})()
    events = type("Events", (), {"quitting": _Event()})()
    return type("Env", (), {"runner": runner, "events": events, "parsed_options": None})()


def run_controller(tmp_path, runner_class_name, port):
    env = environment(runner_class_name)
    controller = mlc.start_controller(
        env, env={"MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(port)}, directory=str(tmp_path)
    )
    return env, controller


def test_start_controller_serves_and_stops_on_quitting(tmp_path):
    port = free_port()
    env, _ = run_controller(tmp_path, "LocalRunner", port)
    assert listening(port)
    for listener in env.events.quitting.listeners:
        listener()
    assert not listening(port)


def test_workers_never_serve(tmp_path):
    port = free_port()
    with mock.patch.object(_http, "start_endpoint") as start:
        _, controller = run_controller(tmp_path, "WorkerRunner", port)
    controller.stop()
    start.assert_not_called()
    assert not listening(port)


def test_a_failing_server_is_logged_and_the_controller_still_runs(tmp_path, caplog):
    with mock.patch.object(_http, "start_endpoint", side_effect=RuntimeError("boom")):
        _, controller = run_controller(tmp_path, "LocalRunner", free_port())
    controller.stop()
    assert controller is not None
    assert [r.getMessage() for r in caplog.records] == [
        "live controls HTTP endpoint failed to start: RuntimeError: boom"
    ]


def test_externally_managed(tmp_path, caplog):
    caplog.set_level(logging.DEBUG)
    (tmp_path / "externally-managed").touch()
    port = free_port()
    assert _http.start_endpoint(str(tmp_path), {"MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(port)}) is None
    assert len(caplog.records) == 1
    assert "externally managed" in caplog.records[0].getMessage()
    assert caplog.records[0].levelname == "WARNING"
    assert not listening(port)
