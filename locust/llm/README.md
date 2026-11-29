# maxoperf-locust-llm

Load-test LLM streaming APIs (OpenAI-compatible and Anthropic) from any Locust user, and see time to
first token and token rates. No telemetry; it talks only to the URL you give it.

## Install

```bash
pip install https://github.com/MaxoPerf/load-testing-plugins/releases/download/locust-llm-v0.1.0/maxoperf_locust_llm-0.1.0-py3-none-any.whl
```

## Example

```python
import os

from locust import User, task
from maxoperf_locust_llm import LLMClient


class Chat(User):
    host = "https://api.openai.com/v1"

    def on_start(self):
        self.llm = LLMClient(self, provider="openai", api_key=os.environ["LLM_API_KEY"])

    @task
    def ask(self):
        r = self.llm.chat("my-model", [{"role": "user", "content": "hi"}],
                          name="chat", extra={"temperature": 0})
        # r.ok, r.error_code, r.ttft_ms, r.output_tokens, r.content
```

A runnable script is in [`examples/locustfile.py`](examples/locustfile.py).

## Options

`LLMClient(user, ...)`. Create one per user.

| Option | Default | Meaning |
| --- | --- | --- |
| `provider` | required | `openai` (base URL includes `/v1`) or `anthropic` (without `/v1`) |
| `api_key` | required | sent as `Authorization: Bearer` or `x-api-key`; surrounding whitespace is removed |
| `base_url` | `user.host` | `http` or `https` URL |
| `include_usage` | `True` | openai only: ask for token usage; turn off for servers that reject `stream_options` |
| `timeout` | `120` | total seconds per call, connect included |
| `ttft_row` | env `MAXOPERF_LLM_TTFT_ROW=1` | also record `<name> [ttft]`; when given, it wins over the env |
| `headers` | none | extra request headers |

`chat(model, messages, name=None, extra=None)` returns an `LLMResult`. `name` defaults to the model.
`extra` is merged into the request body but cannot replace `model`, `messages` or `stream`.
Anthropic requests get `max_tokens: 1024` unless you set it. Redirects are not followed.

## Metrics

Each call records one Locust sample of type `LLM`: response time is the call duration, response size
is the bytes received. The other metrics are on the result; one that cannot be computed from what the
server sent is `None` (nothing is estimated).

| Field | Meaning |
| --- | --- |
| `duration_ms` | send start to end marker (or to the failure) |
| `ttft_ms` | send start to the first event carrying text, reasoning or tool-call arguments |
| `input_tokens`, `output_tokens` | as reported by the server |
| `inter_token_latency_ms` | (last token event - first) / (`output_tokens` - 1) |
| `output_tokens_per_second` | `output_tokens` / duration |
| `content` | the text received; partial when the call failed |
| `status_code`, `bytes_received` | HTTP status, body bytes read |

Failure codes (`error_code`, and the text in Locust's failure table): `http_<status>`,
`provider_error`, `stream_truncated`, `timeout`, `connect_error`, `config_error` (the request could not
be built; nothing was sent). A failed call keeps only `duration_ms`. A call interrupted because the
test is stopping is not recorded.

The `[ttft]` row is a second sample whose response time is `ttft_ms`, for successful calls. It counts
in request totals, and under Taurus it also counts against the iteration limit.

Timing is measured in the load generator: a CPU-saturated generator inflates `ttft_ms`. Watch its CPU
and add workers before trusting the numbers.

## Versions

| Python | Locust |
| --- | --- |
| 3.11 | 2.47.0 |
| 3.13 | latest 2.x |

Requires `locust>=2.38` and `urllib3>=2.2`; the two rows above are what is tested.

## More

Run it at scale on [MaxoPerf](https://www.maxoperf.com).

Apache-2.0. Locust is a trademark of its owners; this plugin is independent and not endorsed by them.
