"""Incremental SSE + provider parser, fed with (bytes, arrival time). No I/O, no gevent."""

import json
from dataclasses import dataclass


@dataclass(frozen=True)
class LLMResult:
    """Outcome of one call. A metric that is absent is None; nothing is estimated."""

    ok: bool
    error_code: str | None
    status_code: int | None
    duration_ms: float
    ttft_ms: float | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    inter_token_latency_ms: float | None = None
    output_tokens_per_second: float | None = None
    content: str = ""
    bytes_received: int = 0


def _count(value, previous):
    """A server-reported token count; anything unusable keeps what was already seen."""
    if type(value) in (int, float) and value >= 0 and value % 1 == 0:
        return int(value)
    return previous


def _object(data):
    obj = json.loads(data)
    if not isinstance(obj, dict):
        raise ValueError("a data payload must be a JSON object")
    return obj


def _string(value):
    """A delta field; anything but a string is ignored: no text and no token."""
    return value if isinstance(value, str) else ""


class StreamParser:
    def __init__(self, provider):
        self._handle = self._openai if provider == "openai" else self._anthropic
        self._buffer = bytearray()
        self._event = None
        self._data = []
        self._text = []
        self._input = self._output = None
        self._first = self._last = None  # arrival times of token events
        self._token_events = 0
        self.done = False
        self.error_code = None

    def feed(self, data, now):
        self._buffer += data
        while not (self.done or self.error_code):
            end = self._buffer.find(b"\n")
            if end < 0:
                return
            line = bytes(self._buffer[:end]).removesuffix(b"\r")
            del self._buffer[: end + 1]
            try:
                self._line(line, now)
            except (ValueError, AttributeError, TypeError, RecursionError):
                # Not UTF-8, not JSON, or JSON of the wrong shape.
                self.error_code = "provider_error"

    def _line(self, line, now):
        if not line:
            event, data = self._event, "\n".join(self._data) if self._data else None
            self._event, self._data = None, []
            if data is not None and not data.strip():
                data = None  # keepalive
            if event == "error":
                self.error_code = "provider_error"  # whatever its data holds
            elif event is not None or data is not None:
                self._handle(event, data, now)
            return
        field, _, value = line.decode("utf-8").partition(":")
        value = value.removeprefix(" ")
        if field == "data":
            self._data.append(value)
        elif field == "event":
            self._event = value

    def _token(self, now):
        if self._first is None:
            self._first = now
        self._last = now
        self._token_events += 1

    def _openai(self, event, data, now):
        if data == "[DONE]":
            self.done = True
            return
        if data is None:
            return
        obj = _object(data)
        if obj.get("error") is not None:
            self.error_code = "provider_error"
            return
        usage = obj.get("usage")
        if usage:
            self._input = _count(usage.get("prompt_tokens"), self._input)
            self._output = _count(usage.get("completion_tokens"), self._output)
        token = False
        for choice in obj.get("choices") or []:
            delta = choice.get("delta") or {}
            content = _string(delta.get("content"))
            if content:
                self._text.append(content)
                token = True
            if _string(delta.get("reasoning_content")) or _string(delta.get("reasoning")):
                token = True
            calls = delta.get("tool_calls") or []
            if any(_string((c.get("function") or {}).get("arguments")) for c in calls):
                token = True
        if token:
            self._token(now)

    def _anthropic(self, event, data, now):
        obj = {} if data is None else _object(data)
        kind = event or obj.get("type")
        if kind == "error":
            self.error_code = "provider_error"
        elif kind == "message_stop":
            self.done = True
        elif kind == "message_start":
            usage = obj.get("message", {}).get("usage") or {}
            self._input = _count(usage.get("input_tokens"), self._input)
        elif kind == "message_delta":
            usage = obj.get("usage") or {}
            self._output = _count(usage.get("output_tokens"), self._output)
        elif kind == "content_block_delta":
            delta = obj.get("delta") or {}
            key = {"text_delta": "text", "thinking_delta": "thinking",
                   "input_json_delta": "partial_json"}.get(delta.get("type"))
            if key and _string(delta.get(key)):
                if key == "text":
                    self._text.append(delta[key])
                self._token(now)

    def result(self, start, end, *, status_code, error_code, bytes_received):
        base = dict(
            ok=error_code is None,
            error_code=error_code,
            status_code=status_code,
            duration_ms=(end - start) * 1000,
            content="".join(self._text),
            bytes_received=bytes_received,
        )
        if error_code:
            return LLMResult(**base)
        output = self._output
        itl = None
        if output is not None and output >= 2 and self._token_events >= 2:
            itl = (self._last - self._first) * 1000 / (output - 1)
        return LLMResult(
            **base,
            ttft_ms=None if self._first is None else (self._first - start) * 1000,
            input_tokens=self._input,
            output_tokens=output,
            inter_token_latency_ms=itl,
            output_tokens_per_second=None if output is None or end <= start else output / (end - start),
        )
