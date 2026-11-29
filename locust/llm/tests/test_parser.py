import pytest
from conftest import FIXTURE_MODELS, PROVIDERS, fixture, summary

from maxoperf_locust_llm._parser import StreamParser


def parse(provider, body, size=None, clock=None):
    parser = StreamParser(provider)
    size = size or len(body) or 1
    for i in range(0, len(body), size):
        parser.feed(body[i : i + size], clock(i) if clock else 1.0)
    return parser


def finish(parser, start=0.0, end=2.0):
    error = parser.error_code or (None if parser.done else "stream_truncated")
    return parser.result(start, end, status_code=200, error_code=error, bytes_received=0)


@pytest.mark.parametrize("size", [1, 7, None])
@pytest.mark.parametrize("model", FIXTURE_MODELS)
@pytest.mark.parametrize("provider", PROVIDERS)
def test_fixtures(provider, model, size):
    body, expected = fixture(provider, model)
    assert summary(finish(parse(provider, body, size))) == expected


def openai(*payloads):
    return b"".join(b"data: " + p + b"\n\n" for p in payloads)


def delta(body):
    return b'{"choices":[{"delta":' + body + b"}]}"


def usage(n):
    return b'{"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":%d}}' % n


def run(provider, events, start=10.0, end=12.0):
    """events: (arrival time, bytes)."""
    parser = StreamParser(provider)
    for at, data in events:
        parser.feed(data, at)
    return finish(parser, start, end)


def test_metric_math():
    a, b, c = (openai(delta(b'{"content":"x"}')) for _ in range(3))
    r = run("openai", [(10.5, a), (10.7, b), (11.1, c), (12.0, openai(usage(5), b"[DONE]"))])
    assert r.ok
    assert r.duration_ms == pytest.approx(2000)
    assert r.ttft_ms == pytest.approx(500)
    assert r.inter_token_latency_ms == pytest.approx(600 / 4)
    assert r.output_tokens_per_second == pytest.approx(2.5)
    assert (r.input_tokens, r.output_tokens) == (3, 5)


@pytest.mark.parametrize(
    "tokens,output",
    [(3, 1), (1, 5)],
    ids=["one-output-token", "one-token-event"],
)
def test_itl_absent(tokens, output):
    events = [(10.1 + i, openai(delta(b'{"content":"x"}'))) for i in range(tokens)]
    r = run("openai", events + [(12.0, openai(usage(output), b"[DONE]"))])
    assert r.ok and r.inter_token_latency_ms is None
    assert r.output_tokens_per_second == pytest.approx(output / 2)


@pytest.mark.parametrize(
    "body",
    [
        b'{"reasoning_content":"r"}',
        b'{"reasoning":"r"}',
        b'{"tool_calls":[{"function":{"arguments":"{"}}]}',
    ],
)
def test_non_text_deltas_set_ttft(body):
    r = run("openai", [(10.25, openai(delta(body))), (12.0, openai(b"[DONE]"))])
    assert r.ttft_ms == pytest.approx(250) and r.content == ""


@pytest.mark.parametrize(
    "kind,key", [("thinking_delta", "thinking"), ("input_json_delta", "partial_json")]
)
def test_anthropic_non_text_deltas(kind, key):
    def event(value):
        return (
            'event: content_block_delta\ndata: {"type":"content_block_delta",'
            f'"delta":{{"type":"{kind}","{key}":"{value}"}}}}\n\n'
        ).encode()

    stop = b'event: message_stop\ndata: {"type":"message_stop"}\n\n'
    r = run("anthropic", [(10.1, event("")), (10.5, event("a")), (12.0, stop)])
    assert r.ttft_ms == pytest.approx(500) and r.content == ""


def test_end_marker_without_token():
    r = run("openai", [(12.0, openai(delta(b'{"role":"assistant","content":""}'), b"[DONE]"))])
    assert r.ok and r.ttft_ms is None and r.inter_token_latency_ms is None
    assert r.input_tokens is None and r.output_tokens_per_second is None


def test_failure_keeps_only_duration():
    r = run("openai", [(10.5, openai(delta(b'{"content":"x"}'), usage(5)))])
    assert (r.ok, r.error_code, r.content) == (False, "stream_truncated", "x")
    assert r.duration_ms == pytest.approx(2000)
    assert r.ttft_ms is r.input_tokens is r.output_tokens is None
    assert r.inter_token_latency_ms is r.output_tokens_per_second is None


@pytest.mark.parametrize("size", [1, None])
def test_sse_edges(size):
    body = (
        ": keep-alive\r\nretry: 5\r\n\r\n"
        'data: {"choices":[{"delta":{"content":"é€"}}],\r\n'
        'data:"error":null}\r\n\r\n'
        "data: [DONE]\r\n\r\n"
        "data: ignored after the end marker\r\n\r\n"
    ).encode()
    r = finish(parse("openai", body, size))
    assert r.ok and r.content == "é€"


@pytest.mark.parametrize(
    "provider,body",
    [
        ("openai", b"data: not json\n\n"),
        ("openai", b"data: [1]\n\n"),
        ("openai", b'data: {"choices":1}\n\n'),
        ("openai", b'data: {"choices":["x"]}\n\n'),
        ("openai", b"data: \xff\n\n"),
        ("openai", b'event: error\ndata: {"message":"x"}\n\n'),
        ("openai", b'data: {"error":"boom"}\n\n'),
        ("anthropic", b"event: error\n\n"),
        ("anthropic", b'data: {"type":"error"}\n\n'),
        ("anthropic", b"event: ping\ndata: nope\n\n"),
    ],
)
def test_bad_data_is_provider_error(provider, body):
    r = finish(parse(provider, body))
    assert (r.ok, r.error_code) == (False, "provider_error")


@pytest.mark.parametrize("data", [b"null", b"[]", b"0", b'"x"', b"true"])
@pytest.mark.parametrize("provider,prefix", [("openai", b""), ("anthropic", b""),
                                             ("anthropic", b"event: ping\n")])
def test_json_that_is_not_an_object_is_provider_error(provider, prefix, data):
    r = finish(parse(provider, prefix + b"data: " + data + b"\n\n"))
    assert (r.ok, r.error_code) == (False, "provider_error")


@pytest.mark.parametrize("value", [b"5", b"true", b'{"a":1}', b'["a"]'])
@pytest.mark.parametrize(
    "body",
    [b'{"content":%s}', b'{"reasoning":%s}', b'{"reasoning_content":%s}',
     b'{"tool_calls":[{"function":{"arguments":%s}}]}'],
)
def test_openai_delta_fields_that_are_not_strings_are_ignored(body, value):
    r = finish(parse("openai", openai(delta(body % value), b"[DONE]")))
    assert (r.ok, r.ttft_ms, r.content) == (True, None, "")


@pytest.mark.parametrize("value", [b"5", b"true", b'{"a":1}', b'["a"]'])
@pytest.mark.parametrize(
    "kind,key", [(b"text_delta", b"text"), (b"thinking_delta", b"thinking"),
                 (b"input_json_delta", b"partial_json")]
)
def test_anthropic_delta_fields_that_are_not_strings_are_ignored(kind, key, value):
    body = (b'event: content_block_delta\ndata: {"delta":{"type":"%s","%s":%s}}\n\n'
            % (kind, key, value))
    r = finish(parse("anthropic", body + b"event: message_stop\n\n"))
    assert (r.ok, r.ttft_ms, r.content) == (True, None, "")


OPENAI_DONE = b"data: [DONE]\n\n"
STOP = b"event: message_stop\n\n"


@pytest.mark.parametrize("keepalive", [b"data:\n\n", b"data: \n\n", b"data:\ndata:\n\n"])
@pytest.mark.parametrize("provider,end", [("openai", OPENAI_DONE), ("anthropic", STOP)])
def test_empty_data_events_are_ignored(provider, end, keepalive):
    r = finish(parse(provider, keepalive + end))
    assert (r.ok, r.ttft_ms) == (True, None)


def test_anthropic_type_comes_from_the_event_line_else_the_data():
    assert finish(parse("anthropic", b'data: {"type":"message_stop"}\n\n')).ok
    assert finish(parse("anthropic", b'event: message_stop\ndata: {"type":"ping"}\n\n')).ok


def test_anthropic_end_marker_without_data_line():
    assert finish(parse("anthropic", STOP)).ok
    assert finish(parse("anthropic", b"event: message_stop\ndata:\n\n")).ok


@pytest.mark.parametrize("data", [b"", b"data:\n", b"data: [DONE]\n", b"data: not json\n",
                                  b'data: {"type":"message_stop"}\n'])
@pytest.mark.parametrize("provider", PROVIDERS)
def test_any_error_event_is_provider_error(provider, data):
    r = finish(parse(provider, b"event: error\n" + data + b"\n"))
    assert (r.ok, r.error_code) == (False, "provider_error")


@pytest.mark.parametrize(
    "value,expected", [(b"7", 7), (b"7.0", 7), (b"0", 0), (b"-1", None), (b"7.5", None),
                       (b'"7"', None), (b"true", None), (b"1e999", None)]
)
def test_usage_counts_are_non_negative_integral_numbers(value, expected):
    body = openai(b'{"usage":{"prompt_tokens":%s,"completion_tokens":%s}}' % (value, value),
                  b"[DONE]")
    r = finish(parse("openai", body))
    assert (r.input_tokens, r.output_tokens) == (expected, expected)
    assert type(r.input_tokens) is type(expected)
    body = (b'event: message_start\ndata: {"message":{"usage":{"input_tokens":%s}}}\n\n'
            b'event: message_delta\ndata: {"usage":{"output_tokens":%s}}\n\n' % (value, value))
    r = finish(parse("anthropic", body + STOP))
    assert (r.input_tokens, r.output_tokens) == (expected, expected)


@pytest.mark.parametrize("later", [b"null", b"{}", b'{"prompt_tokens":null,"completion_tokens":-1}'])
def test_later_empty_usage_never_clears_openai_counts(later):
    r = finish(parse("openai", openai(usage(5), b'{"usage":%s}' % later, b"[DONE]")))
    assert (r.input_tokens, r.output_tokens) == (3, 5)


@pytest.mark.parametrize("later", [b"null", b"{}", b'{"input_tokens":null,"output_tokens":null}'])
def test_later_empty_usage_never_clears_anthropic_counts(later):
    body = (b'event: message_start\ndata: {"message":{"usage":{"input_tokens":3}}}\n\n'
            b'event: message_delta\ndata: {"usage":{"output_tokens":5}}\n\n'
            b'event: message_start\ndata: {"message":{"usage":%s}}\n\n'
            b'event: message_delta\ndata: {"usage":%s}\n\n' % (later, later))
    r = finish(parse("anthropic", body + STOP))
    assert (r.input_tokens, r.output_tokens) == (3, 5)
