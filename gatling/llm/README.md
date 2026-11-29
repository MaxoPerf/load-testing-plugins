# MaxoPerf LLM streaming for Gatling

Load test OpenAI and Anthropic style streaming APIs from Gatling and see **time to first token**,
token counts and output rate. One `llm(...)` call sends one streaming request and logs one sample;
its response time is the whole call.

No dependencies beyond what Gatling already ships, Java 11+. Works without MaxoPerf; it sends
nothing anywhere except to the URL you give it.

## Install

Download the jar for your Gatling line from the GitHub release and check it against `SHA256SUMS`:

| Gatling | Jar |
| --- | --- |
| 3.16.x | `maxoperf-gatling-llm-0.1.0.jar` |
| 3.9.x | `maxoperf-gatling-llm-gatling39-0.1.0.jar` |

```bash
base=https://github.com/MaxoPerf/load-testing-plugins/releases/download/gatling-llm-v0.1.0
curl -fLO "$base/maxoperf-gatling-llm-0.1.0.jar"          # or the gatling39 jar
curl -fLO "$base/SHA256SUMS"
sha256sum -c --ignore-missing SHA256SUMS
```

Put it on the simulation's compile and run classpath: the `lib/` directory of a Gatling bundle, or
your build tool's local-file test dependency. Never install both jars.

## Example

Scala:

```scala
import com.maxoperf.gatling.llm.Predef._

exec(
  llm("chat").openai
    .baseUrl("https://api.example.com/v1")
    .apiKey("#{apiKey}")
    .model("your-model")
    .message("user", "Say #{word}")
    .extraBody("""{"temperature":0.2}""")
    .requestTimeout(30.seconds)
    .ttftRow)
```

Java:

```java
import static com.maxoperf.gatling.llm.javaapi.LlmDsl.*;

exec(
    llm("chat").anthropic()
        .baseUrl("https://api.example.com")
        .apiKey("#{apiKey}")
        .model("your-model")
        .message("user", "Say #{word}")
        .requestTimeout(Duration.ofSeconds(30))
        .ttftRow());
```

Complete simulations are in [`examples/`](examples);
`BASE_URL=... MODEL=... LLM_API_KEY=... examples/run.sh` runs one in Docker.

## Options

All strings are Gatling Expression Language.

| Option | Meaning | Default |
| --- | --- | --- |
| `openai` | `POST {baseUrl}/chat/completions`, `Authorization: Bearer` | one of the two is required |
| `anthropic` | `POST {baseUrl}/v1/messages`, `x-api-key`, `anthropic-version: 2023-06-01` | |
| `baseUrl(url)` | openai: including `/v1`. anthropic: without it | required |
| `model(name)` | model | required |
| `apiKey(key)` | API key, surrounding whitespace removed | no auth header |
| `message(role, content)` | one chat message, repeatable; content is JSON escaped | none |
| `extraBody(json)` | JSON object of further fields (anthropic `system` goes here). Never replaces `model`, `messages` or `stream`. Values substituted into it by the Expression Language are not escaped | none |
| `includeUsage(boolean)` | openai: send `stream_options.include_usage`; turn off for servers that reject it | `true` |
| `requestTimeout(duration)` | limit for the whole call, including the stream | 120 s |
| `ttftRow`, `ttftRow(boolean)` | also log `<name> [ttft]` with the time to first token, for successful calls that have one. It counts in request totals. The code option beats the environment | env `MAXOPERF_LLM_TTFT_ROW=1`, else off |

anthropic requests get `max_tokens: 1024` unless `extraBody` sets it.

## Session attributes

Set after each call, so that you can check them. An attribute that does not apply is removed.

| Attribute | Type | Meaning | Present |
| --- | --- | --- | --- |
| `duration_ms` | `Long` | send to end of stream (or to the failure) | always |
| `ttft_ms` | `Long` | send to first token: text, reasoning or tool-call arguments | success with a token |
| `input_tokens`, `output_tokens` | `Long` | as reported by the server, never estimated | success, if reported |
| `inter_token_latency_ms` | `Double` | (last token time - first) / (`output_tokens` - 1) | 2+ output tokens and 2+ token events |
| `output_tokens_per_second` | `Double` | `output_tokens` / duration in seconds | success, if reported |
| `error_code` | `String` | failure code | failures |

## Failures

A failed call is a KO sample whose response code and message are one of these, and marks the session
failed: `http_<status>` (anything but 2xx; redirects are not followed), `provider_error` (error
event, malformed JSON, or a line or event over 1 MiB in the stream), `stream_truncated` (closed
without the end marker), `timeout`, `connect_error`.

A request that cannot be built (`config_error: invalid_url`, `invalid_request_header`,
`invalid_extra_body`, or an unresolved expression) sends nothing and is reported the way Gatling
reports any unbuildable request: an error, not a request; the attributes above are left as they were.

A call still running when the test stops (`maxDuration`, abort) is not recorded.

## Limits

These requests use the JDK HTTP client (HTTP/1.1), not Gatling's HTTP engine. So:

- the `http` protocol settings (`baseUrl`, proxy, TLS, headers) do not apply. A proxy is set with the
  JVM's `-Dhttps.proxyHost` and friends, trust with the JVM trust store;
- `throttle(...)` does not limit them;
- the HTML report's connection statistics do not include them.

## Tool versions

| Tool | Tested |
| --- | --- |
| Gatling | 3.9.5 and 3.16.1 |
| Java | 17 (jars target 11) |

## Build and test

`scripts/test.sh gatling/llm` and `gatling/llm/build.sh <outdir>` from the repository root; both
need only Docker.

Gatling is a trademark of Gatling Corp. This plugin is independent and is not endorsed by Gatling Corp.

Run it at scale on [MaxoPerf](https://www.maxoperf.com).
