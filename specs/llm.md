# LLM streaming

Providers: `openai` and `anthropic`.

| | openai | anthropic |
| --- | --- | --- |
| Base URL convention | includes `/v1` | without `/v1` |
| Path | `POST {base}/chat/completions` | `POST {base}/v1/messages` |
| Auth | `Authorization: Bearer` | `x-api-key` + `anthropic-version: 2023-06-01` |
| Forced body | `stream: true`; `stream_options.include_usage: true` (option `includeUsage`, default on, for servers that reject it) | `stream: true`; `max_tokens` 1024 if the user gave none |
| First-token event | first delta with non-empty `content`, `reasoning_content`, `reasoning`, or tool-call arguments | first `content_block_delta` (`text_delta`, `thinking_delta`, `input_json_delta`) with non-empty payload |
| Usage | `usage.prompt_tokens`, `usage.completion_tokens` | `message_start.message.usage.input_tokens`, last `message_delta.usage.output_tokens` |
| End marker | `data: [DONE]` | `event: message_stop` |
| Error event | `data:` object with `error` | `event: error` |

The user supplies base URL, API key, model, messages and any extra body fields. Extra
fields never replace `model`, `messages` or `stream` (the plugin's values win).
Success requires a 2xx status; any other status is `http_<status>`. Total request
timeout defaults to 120 s. API keys never appear in logs, samples or errors. One
exception: the JMeter sampler treats a key shorter than 8 characters as a placeholder
for a local server and does not redact it.

## Metrics (never guess)

| Name | Definition | Present when |
| --- | --- | --- |
| `duration_ms` | send start to end marker | always (also on failure: to failure) |
| `ttft_ms` | send start to first token-bearing event | success and such an event arrived |
| `input_tokens`, `output_tokens` | server-reported usage only | server reported them |
| `inter_token_latency_ms` | (last token event time - first) / (`output_tokens` - 1) | `output_tokens` >= 2 and >= 2 token events |
| `output_tokens_per_second` | `output_tokens` / (`duration_ms` / 1000) | `output_tokens` reported |

`send start` is immediately before the request is sent, so durations include connect
and TLS time.

Failure codes (a failed request records only duration and the code): `http_<status>`,
`provider_error`, `stream_truncated` (stream closed without end marker), `timeout`,
`connect_error`. A call that cannot be built (invalid options, bad JSON) is
`config_error` (or a script error where the tool has no failed sample for it) and
sends nothing. End marker with no token event = success with no `ttft_ms`. Malformed
JSON in the stream = `provider_error`. A timeout while connecting = `timeout`. A call
interrupted because the test is stopping is not recorded.

## Parsing rules (all four tools)

- An empty `data:` event (keepalive) is ignored.
- The Anthropic event type is the `event:` line, else the data object's `type`.
- `event: message_stop` and `event: error` count even with no data line.
- A data payload that is valid JSON but not an object (`null` included) is
  `provider_error`.
- A delta field that is not a string is ignored: neither an error nor a token.
- Any `event: error` fails the call as `provider_error`, whatever its data holds.
- Usage counts are non-negative integral numbers (`7.0` is accepted, a negative value
  is ignored). A later empty or null `usage` never clears counts already seen.
- The API key is trimmed.

## Opt-in TTFT row

The default is one sample per call. When enabled, a second sample named
`<name> [ttft]` whose response time is `ttft_ms` is emitted for successful calls that
have one. It counts in request totals. Switch: code option (when given it wins), or
env `MAXOPERF_LLM_TTFT_ROW=1`. In JMeter the opt-in is adding the element; the env
switch does not apply, and the extra sampler is seen by timers, throughput timers,
assertions and Transaction Controller totals.

## Per tool

k6: all five `http_*` samples are emitted for every call, so `http_req_waiting` is 0
when there is no TTFT; these calls do not feed `http_req_failed` or `--http-debug`.

| Tool | One sample per call | Extras | TTFT row |
| --- | --- | --- | --- |
| JMeter | sampler "LLM Streaming Request (MaxoPerf)"; time = duration, JMeter `Latency` = TTFT | variables `llm_ttft_ms`, `llm_input_tokens`, `llm_output_tokens`, `llm_inter_token_latency_ms`, `llm_output_tokens_per_second` (removed when absent) | separate element "LLM TTFT Result (MaxoPerf)" placed after the sampler |
| k6 | built-in `http_reqs`, `http_req_duration`, `http_req_connecting`, `http_req_tls_handshaking`, `http_req_waiting` (= TTFT), all with the same tags and timestamp | Trend `llm_ttft`, `llm_duration`, `llm_inter_token_latency`, `llm_output_tokens_per_second`; Counter `llm_input_tokens`, `llm_output_tokens`; Rate `llm_request_failed`; tags `provider`, `model`, `name` | option `ttftRow` or env |
| Locust | `events.request` with `request_type="LLM"`, `response_time`=duration, `response_length`=bytes received | result object carries all metrics | option `ttft_row` or env |
| Gatling | one request logged to the stats engine, response time = duration | session attributes with the metric names above | DSL `.ttftRow()` or env |

## Mock server (testkit)

`POST /openai/v1/chat/completions`, `POST /anthropic/v1/messages`. The scenario is the
request `model`. The first token event comes 200 ms after the request, then 4 more at
50 ms steps (5 token events); usage `input=7`, `output=5`.

| `model` | Behaviour |
| --- | --- |
| `mock-ok` | role/start events, 5 tokens (`"t0 "` to `"t4 "`), usage, end marker |
| `mock-no-usage` | same without any usage |
| `mock-no-tokens` | end marker with no token event (and no usage) |
| `mock-truncated` | 2 tokens, then the connection closes without end marker (the chunked body is not terminated) |
| `mock-error-event` | 1 token, then an error event |
| `mock-http-500` | status 500 with JSON error |
| `mock-reasoning` | first token event carries reasoning/thinking text only, then `t1` to `t4` |
| `mock-tool-call` | token events are five tool-call argument deltas |
| `mock-hang` | headers, then nothing for 60 s |

## Fixtures

`fixtures/llm/<provider>/<model>.sse` holds the response body bytes the mock sends and
`<model>.json` the expected result: `status`, `ok`, `errorCode`, `inputTokens`,
`outputTokens`, `content`. `content` is the concatenation of **text** deltas only
(reasoning and tool-call arguments are excluded). Failed results keep the content
received but report no token counts. There are fixtures for `mock-ok`,
`mock-no-usage`, `mock-no-tokens`, `mock-truncated`, `mock-error-event`,
`mock-reasoning` and `mock-tool-call`. `mock-http-500` and `mock-hang` have none:
cover them against the live mock server, plus a connect-timeout test (`timeout`)
against a non-routable address.
