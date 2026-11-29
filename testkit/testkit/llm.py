"""Scripted LLM streams. Behaviour: specs/llm.md. Bytes are deterministic (fixtures record them)."""

import json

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
MODELS = FIXTURE_MODELS + ("mock-http-500", "mock-hang")

FIRST_TOKEN_S = 0.2
TOKEN_STEP_S = 0.05
HANG_S = 60
ARGS = ['{"city":', ' "Pa', "ris", '", "n":', " 1}"]  # concatenates to valid JSON


def error_500(provider):
    error = {"type": "server_error" if provider == "openai" else "api_error", "message": "mock failure"}
    body = {"error": error} if provider == "openai" else {"type": "error", "error": error}
    return json.dumps(body).encode()


def _tokens(model):
    """(kind, text) per token event."""
    if model == "mock-no-tokens":
        return []
    if model == "mock-tool-call":
        return [("args", a) for a in ARGS]
    tokens = [("text", f"t{i} ") for i in range(5)]
    if model == "mock-reasoning":
        tokens[0] = ("reasoning", "thinking ")
    if model == "mock-truncated":
        return tokens[:2]
    if model == "mock-error-event":
        return tokens[:1]
    return tokens


def _data(obj, event=None):
    head = f"event: {event}\n" if event else ""
    return f"{head}data: {json.dumps(obj, separators=(',', ':'))}\n\n".encode()


def _openai(model, usage):
    def chunk(delta=None, finish=None, **extra):
        choices = [] if delta is None else [{"index": 0, "delta": delta, "finish_reason": finish}]
        return _data({"id": "chatcmpl-mock", "object": "chat.completion.chunk", "created": 0,
                      "model": model, "choices": choices, **extra})

    tool = model == "mock-tool-call"
    start = [chunk({"role": "assistant", "content": None if tool else ""})]
    if tool:
        call = {"index": 0, "id": "call_mock", "type": "function",
                "function": {"name": "lookup", "arguments": ""}}
        start.append(chunk({"tool_calls": [call]}))

    tokens = []
    for kind, text in _tokens(model):
        if kind == "args":
            delta = {"tool_calls": [{"index": 0, "function": {"arguments": text}}]}
        else:
            delta = {"content" if kind == "text" else "reasoning_content": text}
        tokens.append([chunk(delta)])

    end = [chunk({}, "tool_calls" if tool else "stop")]
    if usage:
        end.append(chunk(usage={"prompt_tokens": 7, "completion_tokens": 5, "total_tokens": 12}))
    end.append(b"data: [DONE]\n\n")
    error = _data({"error": {"message": "mock failure", "type": "server_error"}})
    return start, tokens, end, error


def _anthropic(model, usage):
    def ev(name, **fields):
        return _data({"type": name, **fields}, name)

    message = {"id": "msg_mock", "type": "message", "role": "assistant", "model": model,
               "content": [], "stop_reason": None, "stop_sequence": None}
    if usage:
        message["usage"] = {"input_tokens": 7, "output_tokens": 1}
    blocks = {
        "text": {"type": "text", "text": ""},
        "reasoning": {"type": "thinking", "thinking": ""},
        "args": {"type": "tool_use", "id": "toolu_mock", "name": "lookup", "input": {}},
    }
    deltas = {
        "text": ("text_delta", "text"),
        "reasoning": ("thinking_delta", "thinking"),
        "args": ("input_json_delta", "partial_json"),
    }

    start = [ev("message_start", message=message)]
    tokens = []
    index, current = -1, None
    for kind, text in _tokens(model):
        frames = []
        if kind != current:
            if current is not None:
                frames.append(ev("content_block_stop", index=index))
            index, current = index + 1, kind
            frames.append(ev("content_block_start", index=index, content_block=blocks[kind]))
            if index == 0:
                frames.append(ev("ping"))
                start += frames  # sent right away, before the first token is due
                frames = []
        delta_type, key = deltas[kind]
        frames.append(ev("content_block_delta", index=index, delta={"type": delta_type, key: text}))
        tokens.append(frames)

    end = [ev("content_block_stop", index=index)] if current else []
    stop = {"stop_reason": "tool_use" if current == "args" else "end_turn", "stop_sequence": None}
    end.append(ev("message_delta", delta=stop, **({"usage": {"output_tokens": 5}} if usage else {})))
    end.append(ev("message_stop"))
    error = ev("error", error={"type": "overloaded_error", "message": "mock failure"})
    return start, tokens, end, error


def script(provider, model):
    """Return (frames, complete).

    frames: list of (due, bytes); due is seconds after the request, or 0 for "right away".
    complete: False means the connection must close without terminating the body.
    """
    usage = model not in ("mock-no-usage", "mock-no-tokens")
    start, tokens, end, error = (_openai if provider == "openai" else _anthropic)(model, usage)
    frames = [(0, f) for f in start]
    for i, token in enumerate(tokens):
        due = FIRST_TOKEN_S + i * TOKEN_STEP_S
        frames += [(due, f) for f in token]
    if model == "mock-truncated":
        return frames, False
    if model == "mock-error-event":
        return frames + [(0, error)], True
    return frames + [(0, f) for f in end], True


def body(provider, model):
    return b"".join(frame for _, frame in script(provider, model)[0])
