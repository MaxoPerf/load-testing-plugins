import http.client
import json
import time

import pytest
from conftest import SPECS

from testkit import llm

PATHS = {"openai": "/openai/v1/chat/completions", "anthropic": "/anthropic/v1/messages"}
FIXTURES = SPECS / "fixtures" / "llm"


def call(port, provider, model, timeout=5):
    conn = http.client.HTTPConnection("localhost", port, timeout=timeout)
    start = time.monotonic()
    conn.request("POST", PATHS[provider], json.dumps({"model": model, "messages": []}))
    return conn, conn.getresponse(), start


def read_timed(response, start):
    """Return (body, [(seconds, chunk)], cut_short)."""
    chunks, cut = [], False
    try:
        while chunk := response.read1(65536):
            chunks.append((time.monotonic() - start, chunk))
    except http.client.IncompleteRead as error:
        chunks.append((time.monotonic() - start, error.partial))
        cut = True
    return b"".join(c for _, c in chunks), chunks, cut


def parse(provider, body):
    """Reference reading of a stream per specs/llm.md: (result, token event count)."""
    content, tokens, usage, ended, error = "", 0, {}, False, False
    for block in body.decode().split("\n\n"):
        fields = dict(line.split(": ", 1) for line in block.splitlines())
        if not fields:
            continue
        if fields["data"] == "[DONE]":
            ended = True
            continue
        data = json.loads(fields["data"])
        if provider == "openai":
            error |= "error" in data
            if data.get("usage"):
                usage = {"in": data["usage"]["prompt_tokens"], "out": data["usage"]["completion_tokens"]}
            for choice in data.get("choices", []):
                delta = choice["delta"]
                args = any(t["function"].get("arguments") for t in delta.get("tool_calls", []))
                tokens += bool(delta.get("content") or delta.get("reasoning_content") or args)
                content += delta.get("content") or ""
        else:
            kind = fields["event"]
            assert kind == data["type"]
            error |= kind == "error"
            ended |= kind == "message_stop"
            if kind == "message_start" and "usage" in data["message"]:
                usage["in"] = data["message"]["usage"]["input_tokens"]
            if kind == "message_delta" and "usage" in data:
                usage["out"] = data["usage"]["output_tokens"]
            if kind == "content_block_delta":
                delta = data["delta"]
                tokens += bool(delta.get("text") or delta.get("thinking") or delta.get("partial_json"))
                content += delta.get("text", "")
    code = "provider_error" if error else None if ended else "stream_truncated"
    result = {"status": 200, "ok": code is None, "errorCode": code,
              "inputTokens": None if code else usage.get("in"),
              "outputTokens": None if code else usage.get("out"), "content": content}
    return result, tokens


def test_fixture_set_is_exact():
    for provider in llm.PROVIDERS:
        names = sorted(p.name for p in (FIXTURES / provider).iterdir())
        assert names == sorted(f"{m}.{ext}" for m in llm.FIXTURE_MODELS for ext in ("json", "sse"))


@pytest.mark.parametrize("provider", llm.PROVIDERS)
@pytest.mark.parametrize("model", llm.FIXTURE_MODELS)
def test_scenario_matches_fixture_and_timing(http_port, provider, model):
    conn, response, start = call(http_port, provider, model)
    assert response.status == 200
    assert response.headers["Content-Type"] == "text/event-stream"
    body, chunks, cut = read_timed(response, start)
    conn.close()

    assert body == (FIXTURES / provider / f"{model}.sse").read_bytes()
    assert cut == (model == "mock-truncated")
    expected = json.loads((FIXTURES / provider / f"{model}.json").read_text())
    result, token_events = parse(provider, body)
    assert result == expected
    assert token_events == {"mock-no-tokens": 0, "mock-truncated": 2, "mock-error-event": 1}.get(model, 5)

    markers = (b'"content":"t', b'"reasoning_content"', b'"arguments":"{',
               b"text_delta", b"thinking_delta", b"input_json_delta")
    first = next((t for t, chunk in chunks if any(m in chunk for m in markers)), None)
    if token_events:
        assert 0.1 <= first <= 0.3
    if token_events == 5:
        assert 0.3 <= chunks[-1][0] <= 0.6  # four more tokens at 50 ms steps


@pytest.mark.parametrize("provider", llm.PROVIDERS)
def test_http_500_and_keep_alive(http_port, provider):
    conn, response, _ = call(http_port, provider, "mock-http-500")
    assert response.status == 500
    assert json.loads(response.read())["error"]["message"] == "mock failure"
    conn.request("POST", PATHS[provider], json.dumps({"model": "mock-no-tokens"}))
    assert conn.getresponse().read() == llm.body(provider, "mock-no-tokens")


@pytest.mark.parametrize("provider", llm.PROVIDERS)
def test_hang_sends_headers_then_nothing(http_port, provider):
    conn, response, _ = call(http_port, provider, "mock-hang", timeout=1)
    assert response.status == 200
    with pytest.raises(TimeoutError):
        response.read1(1)
    conn.close()
    assert llm.HANG_S == 60


@pytest.mark.parametrize("body,status", [("not json", 400), ("{}", 400), ('{"model":"gpt"}', 404)])
def test_bad_requests(http_port, body, status):
    conn = http.client.HTTPConnection("localhost", http_port, timeout=5)
    conn.request("POST", PATHS["openai"], body)
    assert conn.getresponse().status == status
