# LLM streaming sampler for Apache JMeter

Load-test LLM streaming APIs (OpenAI-compatible and Anthropic) and see time to first token, token
counts and token latency without scripting. Metrics are taken from the stream and never estimated.

## Install

Download
[`maxoperf-jmeter-llm-0.1.0.jar`](https://github.com/MaxoPerf/load-testing-plugins/releases/download/jmeter-llm-v0.1.0/maxoperf-jmeter-llm-0.1.0.jar),
put it in JMeter's `lib/ext` and restart JMeter. It needs no other jars.

![The sampler in the JMeter GUI](screenshot.png)

## Minimal example

Add **Sampler > LLM Streaming Request (MaxoPerf)**, or run [`examples/llm-chat.jmx`](examples/llm-chat.jmx):

```bash
echo "llm.apiKey=$OPENAI_API_KEY" > secrets.properties
jmeter -n -t examples/llm-chat.jmx -l results.jtl -q secrets.properties -Jllm.model=<model>
```

Do not pass the key with `-Jllm.apiKey=...`: JMeter writes every `-J` value to `jmeter.log`. A file
given with `-q` is not logged. Remove `secrets.properties` when you are done.

## Options

All values accept `${...}`; blank means the default.

| Option (property) | Default | Meaning |
| --- | --- | --- |
| Provider (`provider`) | `openai` | `openai` or `anthropic` |
| Base URL (`baseUrl`) | required | openai: including `/v1` (`https://api.openai.com/v1`); anthropic: without it (`https://api.anthropic.com`) |
| API key (`apiKey`) | none | trimmed; sent as `Authorization: Bearer` or `x-api-key` |
| Model (`model`) | required | |
| Messages (`messages`) | required | JSON array |
| Extra body fields (`extraBody`) | none | JSON object; cannot override `model`, `messages`, `stream`. Anthropic gets `max_tokens: 1024` unless set here |
| Total timeout (`timeoutSeconds`) | `120` | whole call, including the stream |
| Ask for token usage (`includeUsage`) | on | openai: `stream_options.include_usage`; switch off for servers that reject it |

Proxy and trust store follow the usual Java system properties. Redirects are not followed and
requests are not retried.

## Results

Each call is one sample: **elapsed** = whole call, **Latency** = time to first token (0 when no token
arrived or the call failed), response data = the generated text (not reasoning or tool arguments).

| Variable | Set when |
| --- | --- |
| `llm_ttft_ms` | a token arrived |
| `llm_input_tokens` | the server reported usage |
| `llm_output_tokens` | the server reported usage |
| `llm_inter_token_latency_ms` | at least 2 output tokens and 2 token events |
| `llm_output_tokens_per_second` | the server reported output tokens |

A variable that does not apply is removed, so a value never survives from an earlier call. All are
removed after a failed call.

| Response code | Meaning |
| --- | --- |
| `200` | the stream reached its end marker |
| `http_<status>` | non-2xx status; response data holds up to the first 4 KiB of the body, key removed |
| `provider_error` | error event or unreadable data in the stream |
| `stream_truncated` | the stream ended without its end marker |
| `timeout` | total timeout (also while connecting), or the Sample Timeout element |
| `connect_error` | connection, DNS or TLS failure |
| `config_error` | invalid options; nothing was sent |

A call interrupted because the test is stopping records no row.

## Separate TTFT row (optional)

Put **LLM TTFT Result (MaxoPerf)** right after the sampler. For each successful call with a first
token it adds one row `<name> [ttft]` whose elapsed time is the time to first token; otherwise it adds
nothing. The environment variable `MAXOPERF_LLM_TTFT_ROW` used by other MaxoPerf plugins has no
effect here.

JMeter treats that element as a normal sampler, even when it records nothing:

- Timers run before it. A Constant or Precise Throughput Timer or a Throughput Shaping Timer scoped
  over both elements counts it and delays it, which lowers the real LLM request rate.
- Thread-group level assertions and pre/post processors apply to it.
- Transaction Controller totals and overall request counts include its row.

So add timers, assertions and processors **as children of the LLM sampler**, not beside it.

## API keys

A key of 8 characters or more never appears in results, variables or messages written by this plugin.
Shorter values are treated as placeholders for servers without authentication and are not removed from
output. Note what JMeter itself does:

- With DEBUG logging enabled for `org.apache.jmeter.testbeans`, JMeter logs every element property,
  including `apiKey` (the same applies to the JDBC password).
- A key typed into the element is saved in the `.jmx` in plain text. Use `${__P(llm.apiKey,)}`: the
  trailing comma makes the default empty (without it JMeter substitutes `1`).

## Tool versions

| Tool | Versions tested |
| --- | --- |
| Apache JMeter | 5.5, 5.6.3 |
| Java | 17 to run the tests; the jar targets Java 11 |

Run the tests (Docker only) from the repository root: `scripts/test.sh jmeter/llm`.

[Run it at scale on MaxoPerf](https://www.maxoperf.com)

Apache and Apache JMeter are trademarks of the Apache Software Foundation. This plugin is independent
and is not endorsed by that project.
