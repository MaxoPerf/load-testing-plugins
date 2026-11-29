package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class RequestBuilderTest {
    private static final String MESSAGES = "[{\"role\":\"user\",\"content\":\"hi\"}]";

    private static JsonNode json(String text) throws IOException {
        return new ObjectMapper().readTree(text.replace('\'', '"'));
    }

    @Test
    void openaiForcesStreamAndUsage() throws IOException {
        assertEquals(json("{'model':'m','messages':" + MESSAGES
                        + ",'stream':true,'stream_options':{'include_usage':true}}"),
                RequestBuilder.build("openai", "m", MESSAGES, null, true));
    }

    @Test
    void forcedKeysOverrideExtraBody() throws IOException {
        String extra = "{\"model\":\"x\",\"messages\":[],\"stream\":false,\"temperature\":0,"
                + "\"stream_options\":{\"include_usage\":false,\"other\":1}}";
        assertEquals(json("{'model':'m','messages':" + MESSAGES + ",'stream':true,'temperature':0,"
                        + "'stream_options':{'include_usage':true,'other':1}}"),
                RequestBuilder.build("openai", "m", MESSAGES, extra, true));
    }

    @Test
    void usageOptOutAddsNoStreamOptions() throws IOException {
        assertEquals(json("{'model':'m','messages':" + MESSAGES + ",'stream':true}"),
                RequestBuilder.build("openai", "m", MESSAGES, " ", false));
    }

    @Test
    void anthropicAddsMaxTokensOnlyWhenAbsent() throws IOException {
        assertEquals(json("{'model':'m','messages':" + MESSAGES + ",'stream':true,'max_tokens':1024}"),
                RequestBuilder.build("anthropic", "m", MESSAGES, "", true));
        assertEquals(5, RequestBuilder.build("anthropic", "m", MESSAGES, "{\"max_tokens\":5}", true)
                .get("max_tokens").asInt());
    }

    @Test
    void rejectsInvalidInput() {
        for (String[] c : new String[][] {
            {"gemini", "m", MESSAGES, null}, {"openai", " ", MESSAGES, null}, {"openai", null, MESSAGES, null},
            {"openai", "m", "{", null}, {"openai", "m", "{}", null}, {"openai", "m", null, null},
            {"openai", "m", MESSAGES + " x", null}, {"openai", "m", MESSAGES, "[1]"},
            {"openai", "m", MESSAGES, "nope"},
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> RequestBuilder.build(c[0], c[1], c[2], c[3], true), String.join(" | ", c[0], c[2] + ""));
        }
    }
}
