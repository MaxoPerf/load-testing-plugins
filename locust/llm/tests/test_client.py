import json
import logging
import socket

import gevent
import pytest
from conftest import fixture
from locust.exception import StopUser

from maxoperf_locust_llm import LLMClient, LLMError

KEY = "sk-sentinel-123456"
MESSAGES = [{"role": "user", "content": "hi"}]
TOKEN = b'data: {"choices":[{"delta":{"content":"x"}}]}\n\n'
DONE = b"data: [DONE]\n\n"


def client(user, url, provider="openai", key=KEY, **kw):
    return LLMClient(user, provider=provider, api_key=key, base_url=url, **kw)


def test_openai_request_shape(events, server):
    s = server()
    extra = {"temperature": 0, "stream": False, "model": "other", "messages": [],
             "stream_options": {"x": 1}}
    result = client(events, s.url + "/v1/", headers={"X-Trace": "t"}).chat("m", MESSAGES, extra=extra)
    assert result.ok
    line, headers, body, _ = s.requests[0]
    assert line == "POST /v1/chat/completions HTTP/1.1"
    assert headers["authorization"] == f"Bearer {KEY}"
    assert headers["content-type"] == "application/json"
    assert headers["accept"] == "text/event-stream"
    assert headers["accept-encoding"] == "identity"
    assert headers["x-trace"] == "t"
    assert "x-api-key" not in headers
    assert json.loads(body) == {
        "temperature": 0, "model": "m", "messages": MESSAGES, "stream": True,
        "stream_options": {"x": 1, "include_usage": True},
    }


def test_openai_api_key_is_trimmed(events, server):
    s = server()
    assert client(events, s.url, key=f" {KEY}\r\n").chat("m", MESSAGES).ok
    assert s.requests[0][1]["authorization"] == f"Bearer {KEY}"


def test_include_usage_off(events, server):
    s = server()
    client(events, s.url, include_usage=False).chat("m", MESSAGES)
    assert "stream_options" not in json.loads(s.requests[0][2])


def test_anthropic_request_shape(events, server):
    s = server()
    s.parts = [b"event: message_stop\ndata: {}\n\n"]
    events.host = s.url
    llm = LLMClient(events, provider="anthropic", api_key=KEY + "\n")
    assert llm.chat("m", MESSAGES).ok
    assert llm.chat("m", MESSAGES, extra={"max_tokens": 5}).ok
    line, headers, body, _ = s.requests[0]
    assert line == "POST /v1/messages HTTP/1.1"
    assert headers["x-api-key"] == KEY
    assert headers["anthropic-version"] == "2023-06-01"
    assert "authorization" not in headers
    assert json.loads(body) == {"model": "m", "messages": MESSAGES, "stream": True,
                                "max_tokens": 1024}
    assert json.loads(s.requests[1][2])["max_tokens"] == 5


def test_connection_is_reused_after_end_marker(events, server):
    s = server()
    llm = client(events, s.url)
    assert llm.chat("m", MESSAGES).ok and llm.chat("m", MESSAGES).ok
    assert s.requests[0][3] == s.requests[1][3]


def test_netrc_does_not_replace_the_key(events, server, monkeypatch, tmp_path):
    netrc = tmp_path / "netrc"
    netrc.write_text("machine 127.0.0.1 login a password b\n")
    netrc.chmod(0o600)
    monkeypatch.setenv("NETRC", str(netrc))
    s = server()
    client(events, s.url).chat("m", MESSAGES)
    assert s.requests[0][1]["authorization"] == f"Bearer {KEY}"


@pytest.mark.parametrize(
    "kwargs",
    [
        {"provider": "gemini", "base_url": "http://x"},
        {"provider": "openai"},
        {"provider": "openai", "base_url": "localhost:80"},
        {"provider": "openai", "base_url": "http://x", "timeout": 0},
        {"provider": "openai", "base_url": "http://x", "api_key": None},
    ],
)
def test_invalid_options_raise_at_construction(events, kwargs):
    with pytest.raises(ValueError):
        LLMClient(events, **{"api_key": KEY, **kwargs})


@pytest.mark.parametrize("extra", [{"x": object()}, {"x": float("nan")}, {"stream_options": 5}])
def test_unbuildable_request_is_config_error_and_sends_nothing(events, server, extra):
    s = server()
    result = client(events, s.url).chat("m", MESSAGES, extra=extra)
    assert (result.ok, result.error_code, result.status_code) == (False, "config_error", None)
    assert s.requests == [] and len(events.fired) == 1


@pytest.mark.parametrize("mode", ["chunked", "close"])
def test_ttft_reflects_arrival_time(events, server, mode):
    s = server()
    s.mode, s.delay = mode, 0.3
    s.parts = [TOKEN] * 4 + [TOKEN + DONE]
    result = client(events, s.url).chat("m", MESSAGES)
    assert result.ok and result.content == "xxxxx"
    assert result.ttft_ms < 600
    assert result.duration_ms > 1200


def test_end_marker_stops_the_clock_and_drain_is_bounded(events, server):
    s = server()
    s.delay = 5
    s.parts = [DONE, b": late\n\n"]
    with gevent.Timeout(3):
        result = client(events, s.url).chat("m", MESSAGES)
    assert result.ok and result.duration_ms < 800


def assert_failed(user, result, code, status):
    assert (result.ok, result.error_code, result.status_code) == (False, code, status)
    assert result.duration_ms >= 0 and result.ttft_ms is None
    assert len(user.fired) == 1
    assert isinstance(user.fired[0]["exception"], LLMError)
    assert str(user.fired[0]["exception"]) == repr(user.fired[0]["exception"]) == code


def test_http_500(events, server):
    s = server()
    s.status = "500 Internal Server Error"
    assert_failed(events, client(events, s.url).chat("m", MESSAGES), "http_500", 500)


def test_redirect_is_not_followed(events, server):
    target, s = server(), server()
    s.status, s.headers = "302 Found", {"Location": target.url + "/steal"}
    result = client(events, s.url, provider="anthropic").chat("m", MESSAGES)
    assert_failed(events, result, "http_302", 302)
    assert target.requests == []


def test_refused_port(events):
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    url = f"http://127.0.0.1:{sock.getsockname()[1]}"
    sock.close()
    assert_failed(events, client(events, url).chat("m", MESSAGES), "connect_error", None)


def test_silent_server_times_out(events, server):
    s = server()
    s.mode = "silent"
    result = client(events, s.url, timeout=0.5).chat("m", MESSAGES)
    assert_failed(events, result, "timeout", None)
    assert 400 < result.duration_ms < 2000


def test_connect_timeout(events):
    result = client(events, "http://10.255.255.1", timeout=1).chat("m", MESSAGES)
    assert_failed(events, result, "timeout", None)


def test_total_deadline_while_streaming(events, server):
    s = server()
    s.delay, s.parts = 0.2, [TOKEN] * 20
    result = client(events, s.url, timeout=0.5).chat("m", MESSAGES)
    assert_failed(events, result, "timeout", 200)
    assert result.content.startswith("x")


@pytest.mark.parametrize("mode", ["cut", "close"])
def test_cut_stream_is_truncated(events, server, mode):
    s = server()
    s.mode, s.parts, s.cut_delay = mode, [TOKEN], 0.5
    result = client(events, s.url).chat("m", MESSAGES)
    assert result.duration_ms > 450  # up to the failure, not up to the last chunk
    assert_failed(events, result, "stream_truncated", 200)
    assert result.content == "x"


def test_foreign_gevent_timeout_propagates(events, server):
    s = server()
    s.mode = "silent"
    with pytest.raises(gevent.Timeout):
        with gevent.Timeout(0.2):
            client(events, s.url).chat("m", MESSAGES)
    assert events.fired == []


@pytest.mark.parametrize("key", [KEY + "\n", KEY[:5] + "\r\n" + KEY[5:], KEY + "☃"])
@pytest.mark.parametrize("provider", ["openai", "anthropic"])
def test_key_never_appears(events, server, caplog, capsys, key, provider):
    caplog.set_level(logging.DEBUG)
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    url = f"http://127.0.0.1:{sock.getsockname()[1]}"
    sock.close()
    llm = client(events, url, provider=provider, key=key)
    result = llm.chat("m", MESSAGES)
    expected = "connect_error" if key == KEY + "\n" else "config_error"
    assert result.error_code == expected
    seen = " ".join([repr(result), repr(llm), str(llm), repr(events.fired), caplog.text,
                     *capsys.readouterr()])
    for part in (KEY, KEY[:5] + "\\r", KEY[5:]):
        assert part not in seen
    assert events.fired[0]["exception"].__context__ is None


def ok_server(server):
    s = server()
    s.parts = [fixture("openai", "mock-ok")[0]]
    return s


def test_one_event_with_all_fields(events, server, monkeypatch):
    monkeypatch.delenv("MAXOPERF_LLM_TTFT_ROW", raising=False)
    s = ok_server(server)
    result = client(events, s.url).chat("m", MESSAGES)
    (event,) = events.fired
    assert event["request_type"] == "LLM" and event["name"] == "m"
    assert event["response_time"] == result.duration_ms
    assert event["response_length"] == result.bytes_received == len(s.parts[0])
    assert event["exception"] is None and event["response"] is None
    assert event["context"] == {} and event["start_time"] > 0
    assert event["url"] == s.url + "/chat/completions"


@pytest.mark.parametrize(
    "option,env,rows",
    [(True, None, 2), (None, "1", 2), (False, "1", 1), (None, "0", 1)],
)
def test_ttft_row(events, server, monkeypatch, option, env, rows):
    monkeypatch.delenv("MAXOPERF_LLM_TTFT_ROW", raising=False)
    if env:
        monkeypatch.setenv("MAXOPERF_LLM_TTFT_ROW", env)
    result = client(events, ok_server(server).url, ttft_row=option).chat("m", MESSAGES, name="chat")
    assert [e["name"] for e in events.fired] == ["chat", "chat [ttft]"][:rows]
    if rows == 2:
        row = events.fired[1]
        assert row["response_time"] == result.ttft_ms and row["response_length"] == 0
        assert row["exception"] is None and row["request_type"] == "LLM"


def test_no_ttft_row_on_failure(events, server):
    s = server()
    s.mode, s.parts = "cut", [TOKEN]
    client(events, s.url, ttft_row=True).chat("m", MESSAGES)
    assert len(events.fired) == 1


def test_stop_user_propagates_and_both_rows_fire(events, server):
    def stop(**kw):
        raise StopUser()

    events.environment.events.request.add_listener(stop)
    with pytest.raises(StopUser):
        client(events, ok_server(server).url, ttft_row=True).chat("m", MESSAGES)
    assert [e["name"] for e in events.fired] == ["m", "m [ttft]"]


@pytest.mark.parametrize("mode", ["silent", "streaming"])
def test_killed_greenlet_records_nothing(events, server, mode):
    s = server()
    if mode == "silent":
        s.mode = "silent"
    else:
        s.delay, s.parts = 5, [TOKEN, DONE]
    greenlet = gevent.spawn(client(events, s.url).chat, "m", MESSAGES)
    gevent.sleep(0.3)
    greenlet.kill()
    assert isinstance(greenlet.value, gevent.GreenletExit)
    assert events.fired == []
