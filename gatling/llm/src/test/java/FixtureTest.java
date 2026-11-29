import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.maxoperf.gatling.llm.LlmBody;
import com.maxoperf.gatling.llm.LlmRequestBuilder;
import com.maxoperf.gatling.llm.LlmResult;
import com.maxoperf.gatling.llm.LlmStream;
import com.maxoperf.gatling.llm.LlmTransport;
import com.maxoperf.gatling.llm.Predef;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import scala.Option;
import scala.Tuple2;
import scala.jdk.javaapi.CollectionConverters;

class FixtureTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final long MS = 1_000_000;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mock-ok",
        "mock-no-usage",
        "mock-no-tokens",
        "mock-truncated",
        "mock-error-event",
        "mock-reasoning",
        "mock-tool-call"
      })
  void matchesEveryFixture(String model) throws IOException {
    for (String provider : new String[] {"openai", "anthropic"}) {
      Path dir = Path.of(System.getProperty("fixtures.dir"), provider);
      byte[] body = Files.readAllBytes(dir.resolve(model + ".sse"));
      JsonNode expected = JSON.readTree(dir.resolve(model + ".json").toFile());
      for (int chunk : new int[] {1, 7, body.length}) {
        LlmStream stream = new LlmStream(provider);
        for (int at = 0; at < body.length; at += chunk) {
          stream.feed(ByteBuffer.wrap(body, at, Math.min(chunk, body.length - at)), at + 1);
        }
        LlmResult result = stream.result(0, body.length + 1, 200);
        String where = provider + "/" + model + " chunk " + chunk;
        assertEquals(expected.get("status").asInt(), result.status(), where);
        assertEquals(expected.get("ok").asBoolean(), result.ok(), where);
        assertEquals(expected.get("errorCode").asText("null"), text(result.errorCode()), where);
        assertEquals(expected.get("inputTokens").asText("null"), text(result.inputTokens()), where);
        assertEquals(expected.get("outputTokens").asText("null"), text(result.outputTokens()), where);
        assertEquals(expected.get("content").asText(), result.content(), where);
      }
    }
  }

  @Test
  void malformedJsonIsProviderError() {
    for (String provider : new String[] {"openai", "anthropic"}) {
      for (String data : new String[] {"{\"a\":", "5", "{} x"}) {
        LlmStream stream = feed(provider, "data: " + data + "\n\n", 1);
        assertTrue(stream.done(), data);
        assertEquals("provider_error", stream.result(0, MS, 200).errorCode().get(), data);
      }
    }
  }

  @Test
  void validJsonThatIsNotAnObjectIsProviderError() {
    for (String provider : new String[] {"openai", "anthropic"}) {
      for (String data : new String[] {"null", "5", "\"x\"", "true", "[]"}) {
        LlmStream stream = feed(provider, "data: " + data + "\n\n", 1);
        assertEquals("provider_error", stream.result(0, MS, 200).errorCode().get(), data);
      }
    }
  }

  @Test
  void nonStringDeltaFieldsAreIgnored() {
    String openai =
        "data: {\"choices\":[{\"delta\":{\"content\":5,\"reasoning\":{},\"reasoning_content\":[\"x\"],"
            + "\"tool_calls\":[{\"function\":{\"arguments\":1}}]}}]}\n\ndata: [DONE]\n\n";
    StringBuilder anthropic = new StringBuilder();
    for (String delta :
        new String[] {
          "\"text_delta\",\"text\":5",
          "\"thinking_delta\",\"thinking\":{}",
          "\"input_json_delta\",\"partial_json\":[1]"
        }) {
      anthropic.append("event: content_block_delta\ndata: {\"delta\":{\"type\":" + delta + "}}\n\n");
    }
    anthropic.append("event: message_stop\n\n");
    for (String[] c : new String[][] {{"openai", openai}, {"anthropic", anthropic.toString()}}) {
      LlmResult result = feed(c[0], c[1], MS).result(0, MS, 200);
      assertTrue(result.ok(), c[0]);
      assertTrue(result.ttftMs().isEmpty(), c[0]);
      assertEquals("", result.content(), c[0]);
    }
  }

  @Test
  void emptyDataEventIsIgnored() {
    for (String provider : new String[] {"openai", "anthropic"}) {
      String end = provider.equals("openai") ? "data: [DONE]" : "event: message_stop\ndata: {}";
      LlmStream stream = feed(provider, "data:\n\ndata: \n\ndata:   \t \n\nevent: ping\ndata:\n\n" + end + "\n\n", MS);
      assertTrue(stream.result(0, MS, 200).ok(), provider);
    }
  }

  @Test
  void anthropicTypeFallsBackToTheDataType() {
    LlmStream stream = feed("anthropic", "data: {\"type\":\"message_stop\"}\n\n", MS);
    assertTrue(stream.result(0, MS, 200).ok());
  }

  @Test
  void endAndErrorEventsCountWithoutData() {
    assertTrue(feed("anthropic", "event: message_stop\n\n", MS).result(0, MS, 200).ok());
    for (String provider : new String[] {"openai", "anthropic"}) {
      for (String sse : new String[] {"event: error\n\n", "event: error\ndata:\n\n"}) {
        LlmStream stream = feed(provider, sse, MS);
        assertTrue(stream.done(), provider + sse);
        assertEquals("provider_error", stream.result(0, MS, 200).errorCode().get(), provider + sse);
      }
    }
  }

  @Test
  void anyErrorEventIsProviderError() {
    for (String provider : new String[] {"openai", "anthropic"}) {
      for (String data : new String[] {"{}", "[DONE]", "oops", "{\"type\":\"message_stop\"}"}) {
        LlmStream stream = feed(provider, "event: error\ndata: " + data + "\n\n", MS);
        assertEquals("provider_error", text(stream.result(0, MS, 200).errorCode()), provider + data);
      }
    }
  }

  @Test
  void usageCountsAreNonNegativeIntegralAndNeverCleared() {
    String[][] cases = {{"7", "7"}, {"7.0", "7"}, {"0", "0"}, {"-1", "null"}, {"7.5", "null"}, {"\"7\"", "null"}};
    for (String[] c : cases) {
      LlmStream stream =
          feed("openai", "data: {\"usage\":{\"completion_tokens\":" + c[0] + "}}\n\ndata: [DONE]\n\n", MS);
      assertEquals(c[1], text(stream.result(0, MS, 200).outputTokens()), c[0]);
    }
    for (String later : new String[] {"null", "{}", "{\"prompt_tokens\":null,\"completion_tokens\":-2}"}) {
      LlmStream stream =
          feed(
              "openai",
              "data: {\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":5}}\n\ndata: {\"usage\":"
                  + later + "}\n\ndata: [DONE]\n\n",
              MS);
      LlmResult result = stream.result(0, MS, 200);
      assertEquals("7 5", text(result.inputTokens()) + " " + text(result.outputTokens()), later);
    }
    LlmResult anthropic =
        feed(
                "anthropic",
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":7}}}\n\n"
                    + "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":5}}\n\n"
                    + "data: {\"type\":\"message_start\",\"message\":{}}\n\n"
                    + "data: {\"type\":\"message_delta\",\"usage\":{}}\n\n"
                    + "event: message_stop\n\n",
                MS)
            .result(0, MS, 200);
    assertEquals("7 5", text(anthropic.inputTokens()) + " " + text(anthropic.outputTokens()));
  }

  @Test
  void apiKeyIsTrimmed() {
    var request =
        LlmTransport.request(
                "anthropic", "http://localhost", Option.apply("  sk-test\r\n"), new byte[0], Duration.ofSeconds(1))
            .toOption()
            .get();
    assertEquals("sk-test", request.headers().firstValue("x-api-key").get());
  }

  @Test
  void toStringHidesTheApiKey() {
    LlmRequestBuilder builder = Predef.llm("chat").openai().apiKey("sk-very-secret");
    for (String text : new String[] {builder.toString(), builder.config().toString()}) {
      assertFalse(text.contains("sk-very-secret"), text);
      assertTrue(text.contains("<redacted>"), text);
      assertTrue(text.contains("chat"), text);
    }
  }

  @Test
  void overlongLinesAndEventsAreProviderErrors() {
    String chunk = "a".repeat(64 * 1024);
    for (String piece : new String[] {chunk, "data: " + chunk + "\n"}) {
      LlmStream stream = new LlmStream("openai");
      stream.feed(bytes("data: "), MS);
      for (int i = 0; i < 40 && !stream.done(); i++) {
        stream.feed(bytes(piece), MS);
      }
      assertTrue(stream.done(), "no limit");
      assertEquals("provider_error", stream.result(0, MS, 200).errorCode().get());
    }
  }

  @Test
  void splitMultibyteAndCrlf() {
    String sse =
        ": comment\r\nretry: 1\r\ndata:{\"choices\":[{\"delta\":\r\n"
            + "data: {\"content\":\"héllo €😀\"}}]}\r\n\r\ndata: [DONE]\r\n\r\n";
    byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
    LlmStream stream = new LlmStream("openai");
    for (byte b : bytes) {
      stream.feed(ByteBuffer.wrap(new byte[] {b}), MS);
    }
    LlmResult result = stream.result(0, 2 * MS, 200);
    assertTrue(result.ok(), result.toString());
    assertEquals("héllo €😀", result.content());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "openai|{\"choices\":[{\"delta\":{\"content\":\"a\"}}]}|true",
        "openai|{\"choices\":[{\"delta\":{\"reasoning_content\":\"a\"}}]}|true",
        "openai|{\"choices\":[{\"delta\":{\"reasoning\":\"a\"}}]}|true",
        "openai|{\"choices\":[{\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\"{\"}}]}}]}|true",
        "openai|{\"choices\":[{\"delta\":{\"content\":\"\"}}]}|false",
        "openai|{\"choices\":[{\"delta\":{\"content\":null}}]}|false",
        "openai|{\"choices\":[{\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\"\"}}]}}]}|false",
        "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"a\"}}|true",
        "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"a\"}}|true",
        "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\"}}|true",
        "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"\"}}|false",
        "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"signature_delta\",\"signature\":\"a\"}}|false"
      })
  void firstTokenKinds(String provider, String data, boolean isToken) {
    String end = provider.equals("openai") ? "[DONE]" : "{\"type\":\"message_stop\"}";
    LlmStream stream = feed(provider, "data: " + data + "\n\n", 3 * MS);
    stream.feed(bytes("data: " + end + "\n\n"), 4 * MS);
    LlmResult result = stream.result(MS, 5 * MS, 200);
    assertTrue(result.ok(), result.toString());
    assertEquals(isToken ? "2" : "null", text(result.ttftMs()));
  }

  @Test
  void metricPresence() {
    // Two token events at 100 ms and 400 ms, end at 1000 ms.
    LlmResult two = run(2, 100, 400);
    assertEquals("100", text(two.ttftMs()));
    assertEquals(1000, two.durationMs());
    assertEquals(300.0, number(two.interTokenLatencyMs()), 1e-6);
    assertEquals(2.0, number(two.outputTokensPerSecond()), 1e-6);
    assertEquals(75.0, number(run(5, 100, 400).interTokenLatencyMs()), 1e-6);

    LlmResult zero = run(0, 100, 400);
    assertTrue(zero.interTokenLatencyMs().isEmpty());
    assertEquals(0.0, number(zero.outputTokensPerSecond()), 1e-6);
    LlmResult one = run(1, 100, 400);
    assertTrue(one.interTokenLatencyMs().isEmpty());
    assertEquals(1.0, number(one.outputTokensPerSecond()), 1e-6);

    LlmResult singleEvent = run(5, 100);
    assertTrue(singleEvent.interTokenLatencyMs().isEmpty());
    LlmResult noUsage = run(-1, 100, 400);
    assertTrue(noUsage.outputTokens().isEmpty());
    assertTrue(noUsage.interTokenLatencyMs().isEmpty());
    assertTrue(noUsage.outputTokensPerSecond().isEmpty());
  }

  @Test
  void bodyBuilding() throws IOException {
    String extra =
        "{\"temperature\":0.2,\"model\":\"other\",\"messages\":[],\"stream\":false,"
            + "\"stream_options\":{\"x\":1}}";
    JsonNode openai = body("openai", "say \"hi\"\n\\", extra, true);
    assertEquals(
        JSON.readTree(
            "{\"temperature\":0.2,\"model\":\"m\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"say \\\"hi\\\"\\n\\\\\"}],\"stream\":true,"
                + "\"stream_options\":{\"x\":1,\"include_usage\":true}}"),
        openai);
    assertFalse(body("openai", "q", null, false).has("stream_options"));
    assertTrue(body("openai", "q", null, true).get("stream_options").get("include_usage").asBoolean());

    JsonNode anthropic = body("anthropic", "q", "{\"system\":\"be brief\"}", true);
    assertEquals(1024, anthropic.get("max_tokens").asInt());
    assertEquals("be brief", anthropic.get("system").asText());
    assertFalse(anthropic.has("stream_options"));
    assertEquals(7, body("anthropic", "q", "{\"max_tokens\":7}", true).get("max_tokens").asInt());

    assertThrows(Exception.class, () -> body("openai", "q", "[1]", true));
    assertThrows(Exception.class, () -> body("openai", "q", "{", true));
  }

  @Test
  void unbuildableRequestsHaveFixedMessages() {
    byte[] body = new byte[0];
    Duration timeout = Duration.ofSeconds(1);
    for (String url : new String[] {"not a url/secret-in-url", "ftp://localhost", ""}) {
      assertEquals(
          "config_error: invalid_url",
          LlmTransport.request("openai", url, Option.empty(), body, timeout).left().get());
    }
    for (String provider : new String[] {"openai", "anthropic"}) {
      assertEquals(
          "config_error: invalid_request_header",
          LlmTransport.request(
                  provider, "http://localhost", Option.apply("sk-secret\nx"), body, timeout)
              .left()
              .get());
    }
  }

  @Test
  void builderRequiresProviderUrlAndModel() {
    LlmRequestBuilder empty = Predef.llm("chat");
    for (LlmRequestBuilder builder :
        new LlmRequestBuilder[] {
          empty.baseUrl("http://localhost").model("m"),
          empty.openai().model("m"),
          empty.anthropic().baseUrl("http://localhost")
        }) {
      assertThrows(IllegalArgumentException.class, () -> builder.build(null, null));
    }
    LlmRequestBuilder full = empty.openai().baseUrl("http://localhost").model("m");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            full.requestTimeout(scala.concurrent.duration.Duration.fromNanos(0)).build(null, null));
    Exception key =
        assertThrows(
            IllegalArgumentException.class, () -> full.apiKey("sk-secret#{").build(null, null));
    assertFalse(key.getMessage().contains("sk-secret"), key.getMessage());
  }

  @Test
  void explicitTtftRowBeatsTheDefault() {
    assertTrue(Predef.llm("a").ttftRow().config().ttftRowEnabled());
    assertFalse(Predef.llm("a").ttftRow(false).config().ttftRowEnabled());
    assertEquals(
        "1".equals(System.getenv("MAXOPERF_LLM_TTFT_ROW")),
        Predef.llm("a").config().ttftRowEnabled());
  }

  private static JsonNode body(String provider, String content, String extra, boolean includeUsage)
      throws IOException {
    List<Tuple2<String, String>> messages = new ArrayList<>();
    messages.add(new Tuple2<>("user", content));
    return JSON.readTree(
        LlmBody.json(
            provider,
            "m",
            CollectionConverters.asScala(messages).toList(),
            Option.apply(extra),
            includeUsage));
  }

  /** OpenAI stream with token events at the given milliseconds; usage of -1 reports none. */
  private static LlmResult run(int outputTokens, long... tokenAtMs) {
    LlmStream stream = new LlmStream("openai");
    for (long at : tokenAtMs) {
      stream.feed(bytes("data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n"), at * MS);
    }
    if (outputTokens >= 0) {
      stream.feed(
          bytes("data: {\"choices\":[],\"usage\":{\"completion_tokens\":" + outputTokens + "}}\n\n"),
          900 * MS);
    }
    stream.feed(bytes("data: [DONE]\n\ndata: ignored after the end\n\n"), 1000 * MS);
    return stream.result(0, 1000 * MS, 200);
  }

  private static LlmStream feed(String provider, String sse, long nanos) {
    LlmStream stream = new LlmStream(provider);
    stream.feed(bytes(sse), nanos);
    return stream;
  }

  private static ByteBuffer bytes(String text) {
    return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
  }

  private static String text(Option<?> value) {
    return value.isDefined() ? String.valueOf(value.get()) : "null";
  }

  private static double number(Option<?> value) {
    return ((Number) value.get()).doubleValue();
  }
}
