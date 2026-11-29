package com.maxoperf.jmeter.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.function.LongSupplier;

/** Server-sent events parser for one OpenAI or Anthropic stream. Not thread safe. */
final class LlmStreamParser {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final boolean anthropic;
    private final LongSupplier nanoClock;
    private final StringBuilder data = new StringBuilder();
    private final StringBuilder content = new StringBuilder();
    private String event = "";
    private boolean hasData;
    private boolean complete;
    private String errorBody;
    private int tokenEvents;
    private long firstTokenNanos;
    private long lastTokenNanos;
    private Long inputTokens;
    private Long outputTokens;

    LlmStreamParser(String provider, LongSupplier nanoClock) {
        this.anthropic = "anthropic".equals(provider);
        this.nanoClock = nanoClock;
    }

    /** @return true when this line completed the first token-bearing event. */
    boolean feedLine(String line) {
        if (line.isEmpty()) {
            return dispatch();
        }
        int colon = line.indexOf(':');
        if (colon == 0) {
            return false; // comment
        }
        String field = colon < 0 ? line : line.substring(0, colon);
        String value = colon < 0 ? "" : line.substring(colon + 1);
        if (value.startsWith(" ")) {
            value = value.substring(1);
        }
        if ("event".equals(field)) {
            event = value;
        } else if ("data".equals(field)) {
            if (hasData) {
                data.append('\n');
            }
            data.append(value);
            hasData = true;
        }
        return false;
    }

    /** The end marker arrived. */
    boolean isComplete() {
        return complete;
    }

    /** A token-bearing event arrived. */
    boolean hasToken() {
        return tokenEvents > 0;
    }

    /** Data of the error event or of the unreadable line, else {@code null}. */
    String errorBody() {
        return errorBody;
    }

    LlmMetrics finish(long durationMs) {
        String error = errorBody != null ? "provider_error" : complete ? null : "stream_truncated";
        if (error != null) {
            return new LlmMetrics(null, null, null, null, content.toString(), error);
        }
        Double interToken = null;
        if (outputTokens != null && outputTokens >= 2 && tokenEvents >= 2) {
            interToken = (lastTokenNanos - firstTokenNanos) / 1e6 / (outputTokens - 1);
        }
        Double perSecond = outputTokens != null && durationMs > 0
                ? outputTokens / (durationMs / 1000.0) : null;
        return new LlmMetrics(inputTokens, outputTokens, interToken, perSecond, content.toString(), null);
    }

    private boolean dispatch() {
        String name = event;
        String payload = data.toString();
        event = "";
        data.setLength(0);
        hasData = false;
        if (complete || errorBody != null) {
            return false;
        }
        // Named events count whatever their data holds, even with none.
        if (control(name, payload)) {
            return false;
        }
        if (payload.trim().isEmpty()) {
            return false; // keepalive
        }
        if (!anthropic && "[DONE]".equals(payload)) {
            complete = true;
            return false;
        }
        JsonNode json;
        try {
            json = MAPPER.readTree(payload);
        } catch (JsonProcessingException e) {
            errorBody = payload;
            return false;
        }
        if (!json.isObject()) {
            errorBody = payload;
            return false;
        }
        if (anthropic && name.isEmpty()) { // no event: line, the data names its type
            name = json.path("type").asText();
            if (control(name, payload)) {
                return false;
            }
        }
        boolean token = anthropic ? anthropic(name, json) : openai(payload, json);
        if (!token) {
            return false;
        }
        lastTokenNanos = nanoClock.getAsLong();
        if (tokenEvents++ == 0) {
            firstTokenNanos = lastTokenNanos;
            return true;
        }
        return false;
    }

    /** Handles the error event and Anthropic's end marker. */
    private boolean control(String name, String payload) {
        if ("error".equals(name)) {
            errorBody = payload;
            return true;
        }
        if (anthropic && "message_stop".equals(name)) {
            complete = true;
            return true;
        }
        return false;
    }

    private boolean openai(String payload, JsonNode json) {
        if (json.hasNonNull("error")) {
            errorBody = payload;
            return false;
        }
        JsonNode usage = json.path("usage");
        inputTokens = number(usage.path("prompt_tokens"), inputTokens);
        outputTokens = number(usage.path("completion_tokens"), outputTokens);
        boolean token = false;
        for (JsonNode choice : json.path("choices")) {
            JsonNode delta = choice.path("delta");
            String text = delta.path("content").asText("");
            if (delta.path("content").isTextual()) {
                content.append(text);
                token |= !text.isEmpty();
            }
            token |= nonEmpty(delta.path("reasoning_content")) || nonEmpty(delta.path("reasoning"));
            for (JsonNode call : delta.path("tool_calls")) {
                token |= nonEmpty(call.path("function").path("arguments"));
            }
        }
        return token;
    }

    private boolean anthropic(String name, JsonNode json) {
        if ("message_start".equals(name)) {
            inputTokens = number(json.path("message").path("usage").path("input_tokens"), inputTokens);
        } else if ("message_delta".equals(name)) {
            outputTokens = number(json.path("usage").path("output_tokens"), outputTokens);
        } else if ("content_block_delta".equals(name)) {
            JsonNode delta = json.path("delta");
            switch (delta.path("type").asText()) {
                case "text_delta":
                    if (delta.path("text").isTextual()) {
                        content.append(delta.path("text").asText());
                    }
                    return nonEmpty(delta.path("text"));
                case "thinking_delta":
                    return nonEmpty(delta.path("thinking"));
                case "input_json_delta":
                    return nonEmpty(delta.path("partial_json"));
                default:
                    return false;
            }
        }
        return false;
    }

    private static boolean nonEmpty(JsonNode node) {
        return node.isTextual() && !node.asText().isEmpty();
    }

    private static Long number(JsonNode node, Long fallback) {
        // 7.0 counts; negative, fractional, out of range, null or non-numbers leave the count as it was.
        return node.isNumber() && node.canConvertToExactIntegral() && node.canConvertToLong() && node.asLong() >= 0
                ? Long.valueOf(node.asLong()) : fallback;
    }
}
