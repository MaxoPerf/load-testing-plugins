package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class LlmStreamParserTest {
    private static final Path FIXTURES = Paths.get("../../specs/fixtures/llm");

    @ParameterizedTest
    @CsvSource({
        "openai,mock-ok,1", "openai,mock-no-usage,1", "openai,mock-no-tokens,0", "openai,mock-truncated,1",
        "openai,mock-error-event,1", "openai,mock-reasoning,1", "openai,mock-tool-call,1",
        "anthropic,mock-ok,1", "anthropic,mock-no-usage,1", "anthropic,mock-no-tokens,0",
        "anthropic,mock-truncated,1", "anthropic,mock-error-event,1", "anthropic,mock-reasoning,1",
        "anthropic,mock-tool-call,1",
    })
    void fixtures(String provider, String model, int firstTokenSignals) throws IOException {
        JsonNode expected = new ObjectMapper()
                .readTree(FIXTURES.resolve(provider).resolve(model + ".json").toFile());
        LlmStreamParser parser = new LlmStreamParser(provider, System::nanoTime);
        int signals = 0;
        for (String line : Files.readAllLines(
                FIXTURES.resolve(provider).resolve(model + ".sse"), StandardCharsets.UTF_8)) {
            signals += parser.feedLine(line) ? 1 : 0;
        }
        LlmMetrics metrics = parser.finish(1000);

        assertEquals(firstTokenSignals, signals);
        assertEquals(expected.get("ok").asBoolean(), metrics.errorCode == null);
        assertEquals(expected.get("errorCode").isNull() ? null : expected.get("errorCode").asText(),
                metrics.errorCode);
        assertEquals(number(expected.get("inputTokens")), metrics.inputTokens);
        assertEquals(number(expected.get("outputTokens")), metrics.outputTokens);
        assertEquals(expected.get("content").asText(), metrics.content);
        assertEquals("provider_error".equals(metrics.errorCode), parser.errorBody() != null);
    }

    private static Long number(JsonNode node) {
        return node.isNull() ? null : node.asLong();
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic"})
    void malformedJsonIsProviderError(String provider) {
        for (String payload : new String[] {"{oops", "[1]"}) {
            LlmStreamParser parser = new LlmStreamParser(provider, System::nanoTime);
            feed(parser, "data: " + payload, "");
            assertEquals("provider_error", parser.finish(1).errorCode);
            assertEquals(payload, parser.errorBody());
        }
    }

    @Test
    void sseFraming() {
        LlmStreamParser parser = new LlmStreamParser("openai", System::nanoTime);
        // comment, unknown field, field without colon, multi-line data, no space after the colon
        assertFalse(parser.feedLine(": keep-alive"));
        assertFalse(parser.feedLine("id: 1"));
        assertFalse(parser.feedLine("retry"));
        assertFalse(parser.feedLine(""));
        feed(parser, "data:{\"choices\":[{\"delta\":", "data: {\"reasoning\":\"x\"}}]}");
        assertTrue(parser.feedLine(""));
        feed(parser, "data: [DONE]", "");
        assertTrue(parser.isComplete());
        feed(parser, "data: {broken", "");
        assertNull(parser.finish(1).errorCode, "nothing after the end marker counts");
    }

    @Test
    void derivedMetrics() {
        AtomicLong clock = new AtomicLong();
        LlmStreamParser parser = new LlmStreamParser("openai", clock::get);
        token(parser, clock, 1_000_000);
        token(parser, clock, 21_000_000);
        token(parser, clock, 41_000_000);
        feed(parser, "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":5}}", "",
                "data: [DONE]", "");
        LlmMetrics metrics = parser.finish(2000);
        assertEquals(10.0, metrics.interTokenLatencyMs); // 40 ms / (5 - 1)
        assertEquals(2.5, metrics.outputTokensPerSecond);
        assertNull(parser.finish(0).outputTokensPerSecond);
    }

    @Test
    void interTokenLatencyNeedsTwoTokensAndTwoEvents() {
        for (int[] c : new int[][] {{1, 3}, {5, 1}}) { // {output_tokens, token events}
            AtomicLong clock = new AtomicLong();
            LlmStreamParser parser = new LlmStreamParser("openai", clock::get);
            for (int i = 0; i < c[1]; i++) {
                token(parser, clock, i * 1_000_000L);
            }
            feed(parser, "data: {\"usage\":{\"completion_tokens\":" + c[0] + "}}", "", "data: [DONE]", "");
            LlmMetrics metrics = parser.finish(1000);
            assertNull(metrics.interTokenLatencyMs);
            assertEquals((double) c[0], metrics.outputTokensPerSecond);
            assertNull(metrics.inputTokens);
        }
    }

    private static LlmMetrics parse(String provider, String... lines) {
        LlmStreamParser parser = new LlmStreamParser(provider, System::nanoTime);
        feed(parser, lines);
        return parser.finish(1000);
    }

    @Test
    void anthropicTypeFallsBackToTheDataObject() {
        LlmMetrics ok = parse("anthropic",
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":7}}}", "",
                "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"a\"}}", "",
                "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":5}}", "",
                "data: {\"type\":\"message_stop\"}", "");
        assertNull(ok.errorCode);
        assertEquals("a", ok.content);
        assertEquals(7L, ok.inputTokens);
        assertEquals(5L, ok.outputTokens);
        assertEquals("provider_error", parse("anthropic", "data: {\"type\":\"error\"}", "").errorCode);
        assertEquals("stream_truncated",
                parse("anthropic", "event: ping", "data: {\"type\":\"message_stop\"}", "").errorCode,
                "the event line wins");
    }

    @Test
    void endAndErrorEventsCountWithoutData() {
        assertNull(parse("anthropic", "event: message_stop", "").errorCode);
        for (String provider : new String[] {"openai", "anthropic"}) {
            assertEquals("provider_error", parse(provider, "event: error", "").errorCode, provider);
        }
    }

    @Test
    void anyErrorEventIsAProviderError() {
        for (String provider : new String[] {"openai", "anthropic"}) {
            for (String data : new String[] {"{\"message\":\"boom\"}", "not json", "[DONE]"}) {
                LlmStreamParser parser = new LlmStreamParser(provider, System::nanoTime);
                feed(parser, "event: error", "data: " + data, "");
                assertEquals("provider_error", parser.finish(1).errorCode, provider + " " + data);
                assertEquals(data, parser.errorBody());
            }
        }
    }

    @Test
    void emptyDataIsIgnored() {
        for (String provider : new String[] {"openai", "anthropic"}) {
            LlmStreamParser parser = new LlmStreamParser(provider, System::nanoTime);
            feed(parser, "data:", "", "data: ", "data:", "", "data:   ", "");
            assertNull(parser.errorBody(), provider);
        }
    }

    @Test
    void nonStringDeltaFieldsAreIgnored() {
        LlmStreamParser openai = new LlmStreamParser("openai", System::nanoTime);
        assertFalse(openai.feedLine("data: {\"choices\":[{\"delta\":{\"content\":5,\"reasoning\":{},"
                + "\"reasoning_content\":[\"x\"],\"tool_calls\":[{\"function\":{\"arguments\":1}}]}}]}"));
        assertFalse(openai.feedLine(""));
        feed(openai, "data: [DONE]", "");
        assertNull(openai.finish(1).errorCode);
        assertEquals("", openai.finish(1).content);
        assertFalse(openai.hasToken());

        LlmStreamParser anthropic = new LlmStreamParser("anthropic", System::nanoTime);
        for (String delta : new String[] {"\"text_delta\",\"text\":5", "\"thinking_delta\",\"thinking\":{}",
                "\"input_json_delta\",\"partial_json\":[1]"}) {
            feed(anthropic, "event: content_block_delta", "data: {\"delta\":{\"type\":" + delta + "}}", "");
        }
        feed(anthropic, "event: message_stop", "");
        assertNull(anthropic.finish(1).errorCode);
        assertEquals("", anthropic.finish(1).content);
        assertFalse(anthropic.hasToken());
    }

    @Test
    void validJsonThatIsNotAnObjectIsProviderError() {
        for (String provider : new String[] {"openai", "anthropic"}) {
            for (String data : new String[] {"null", "5", "\"x\"", "true", "[]"}) {
                assertEquals("provider_error", parse(provider, "data: " + data, "").errorCode, provider + " " + data);
            }
        }
    }

    @Test
    void usageCountsAreNonNegativeWholeNumbersAndNeverCleared() {
        LlmMetrics openai = parse("openai",
                "data: {\"usage\":{\"prompt_tokens\":7.0,\"completion_tokens\":5.0}}", "",
                "data: {\"usage\":{}}", "",
                "data: {\"usage\":null}", "",
                "data: {\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":2.5}}", "",
                "data: {\"usage\":{\"prompt_tokens\":null,\"completion_tokens\":\"9\"}}", "",
                "data: {\"usage\":{\"prompt_tokens\":1e30}}", "",
                "data: [DONE]", "");
        assertEquals(7L, openai.inputTokens);
        assertEquals(5L, openai.outputTokens);
        LlmMetrics anthropic = parse("anthropic",
                "event: message_start", "data: {\"message\":{\"usage\":{\"input_tokens\":-3}}}", "",
                "event: message_delta", "data: {\"usage\":{\"output_tokens\":4.0}}", "",
                "event: message_delta", "data: {\"usage\":null}", "",
                "event: message_stop", "");
        assertNull(anthropic.inputTokens);
        assertEquals(4L, anthropic.outputTokens);
    }

    private static void token(LlmStreamParser parser, AtomicLong clock, long nanos) {
        clock.set(nanos);
        feed(parser, "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}", "");
    }

    private static void feed(LlmStreamParser parser, String... lines) {
        for (String line : lines) {
            parser.feedLine(line);
        }
    }
}
