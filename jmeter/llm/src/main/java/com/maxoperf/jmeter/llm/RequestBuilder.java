package com.maxoperf.jmeter.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Builds the JSON body of a streaming request. */
final class RequestBuilder {
    private static final ObjectMapper MAPPER =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private RequestBuilder() {
    }

    /** Starts from {@code extraBodyJson}; model, messages, stream and usage options override it. */
    static ObjectNode build(String provider, String model, String messagesJson, String extraBodyJson,
                            boolean includeUsage) {
        boolean anthropic = "anthropic".equals(provider);
        if (!anthropic && !"openai".equals(provider)) {
            throw new IllegalArgumentException("unknown provider: " + provider);
        }
        if (model == null || model.trim().isEmpty()) {
            throw new IllegalArgumentException("model is empty");
        }
        JsonNode messages = parse("messages", messagesJson);
        if (!messages.isArray()) {
            throw new IllegalArgumentException("messages must be a JSON array");
        }
        ObjectNode body = MAPPER.createObjectNode();
        if (extraBodyJson != null && !extraBodyJson.trim().isEmpty()) {
            JsonNode extra = parse("extraBody", extraBodyJson);
            if (!extra.isObject()) {
                throw new IllegalArgumentException("extraBody must be a JSON object");
            }
            body = (ObjectNode) extra;
        }
        body.put("model", model);
        body.set("messages", messages);
        body.put("stream", true);
        if (anthropic) {
            if (!body.has("max_tokens")) {
                body.put("max_tokens", 1024);
            }
        } else if (includeUsage) {
            JsonNode options = body.get("stream_options");
            ObjectNode target = options instanceof ObjectNode
                    ? (ObjectNode) options : body.putObject("stream_options");
            target.put("include_usage", true);
        }
        return body;
    }

    private static JsonNode parse(String name, String json) {
        try {
            return MAPPER.readTree(json == null ? "" : json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(name + " is not valid JSON: " + e.getOriginalMessage());
        }
    }
}
