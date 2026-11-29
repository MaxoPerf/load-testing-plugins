package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SamplerUnitTest {
    private JMeterVariables variables;

    @BeforeEach
    void setUp() {
        variables = JMeterSupport.newVariables();
    }

    private static SampleResult ttftFor(SampleResult previous) {
        JMeterContextService.getContext().setPreviousResult(previous);
        return new LlmTtftResultSampler().sample(null);
    }

    /** A finished call as the streaming sampler leaves it. */
    private static SampleResult call(boolean successful, boolean ttft) throws InterruptedException {
        SampleResult result = new SampleResult();
        result.setSampleLabel("chat");
        result.sampleStart();
        Thread.sleep(20);
        if (ttft) {
            result.latencyEnd();
            LlmStreamingSampler.LAST_WITH_TTFT.set(result);
        } else {
            LlmStreamingSampler.LAST_WITH_TTFT.remove();
        }
        result.sampleEnd();
        result.setSuccessful(successful);
        return result;
    }

    @Test
    void noTtftRow() throws InterruptedException {
        assertNull(ttftFor(null));
        assertNull(ttftFor(call(false, true)), "failed by an assertion");
        assertNull(ttftFor(call(true, false)));
    }

    @Test
    void anotherSamplerInBetweenGivesNoRow() throws InterruptedException {
        call(true, true);
        SampleResult other = new SampleResult();
        other.setSuccessful(true);
        assertNull(ttftFor(other));
    }

    @Test
    void aNewCallOrThreadEndForgetsTheEarlierOne() throws InterruptedException {
        SampleResult earlier = call(true, true);
        JMeterSupport.sampler("gemini", "", "").sample(null);
        assertNull(ttftFor(earlier));
        earlier = call(true, true);
        new LlmStreamingSampler().threadFinished();
        assertNull(ttftFor(earlier));
    }

    @Test
    void twoTtftElementsInARowGiveExactlyOneRow() throws InterruptedException {
        SampleResult llm = call(true, true);
        SampleResult row = ttftFor(llm);

        assertNotNull(row);
        assertEquals("chat [ttft]", row.getSampleLabel());
        assertEquals(llm.getLatency(), row.getTime());
        assertEquals(llm.getLatency(), row.getLatency());
        assertEquals(llm.getStartTime(), row.getStartTime());
        assertEquals("200", row.getResponseCode());
        assertTrue(row.isSuccessful());
        assertNull(ttftFor(llm), "previous result unchanged because the first element returned a row");
        assertNull(ttftFor(row));
    }

    @Test
    void configErrorsSendNothingAndRemoveVariables() {
        String[][] cases = { // provider, baseUrl, model, timeout, apiKey
            {"gemini", "http://localhost:1", "m", "", ""},
            {"openai", "", "m", "", ""},
            {"openai", "localhost:1/v1", "m", "", ""},
            {"openai", "http://bad url", "m", "", ""},
            {"openai", "http://localhost:1", "", "", ""},
            {"openai", "http://localhost:1", "m", "0", ""},
            {"openai", "http://localhost:1", "m", "soon", ""},
            {"openai", "http://localhost:1", "m", "", "sk-a\nb"},
        };
        for (String[] c : cases) {
            variables.put("llm_ttft_ms", "9");
            variables.put("llm_output_tokens", "9");
            LlmStreamingSampler sampler = JMeterSupport.sampler(c[0], c[1], c[2]);
            sampler.setTimeoutSeconds(c[3]);
            sampler.setApiKey(c[4]);
            SampleResult result = sampler.sample(null);

            assertEquals("config_error", result.getResponseCode(), String.join("|", c));
            assertEquals("config_error", result.getResponseMessage());
            assertFalse(result.isSuccessful());
            assertEquals(0, result.getLatency());
            assertFalse(result.getResponseDataAsString().isEmpty(), "says why");
            assertNull(variables.get("llm_ttft_ms"));
            assertNull(variables.get("llm_output_tokens"));
        }
    }

    @Test
    void blankPropertiesUseDefaults() {
        // provider, timeout and apiKey blank or missing: the call is sent (and refused: port 1)
        for (String blank : new String[] {null, ""}) {
            LlmStreamingSampler sampler = JMeterSupport.sampler(blank, "http://127.0.0.1:1/v1///", "m");
            sampler.setTimeoutSeconds(blank);
            sampler.setApiKey(blank);
            sampler.setExtraBody(blank);
            SampleResult result = sampler.sample(null);
            sampler.threadFinished();

            assertEquals("connect_error", result.getResponseCode());
            assertTrue(result.getSamplerData().startsWith("POST http://127.0.0.1:1/v1/chat/completions\n"));
            assertTrue(result.getSamplerData().contains("\"include_usage\":true"), "includeUsage defaults on");
        }
    }

    @Test
    void interruptWithoutACallDoesNothing() {
        LlmStreamingSampler sampler = new LlmStreamingSampler();
        sampler.threadStarted();
        assertFalse(sampler.interrupt());
        sampler.threadFinished();
    }
}
