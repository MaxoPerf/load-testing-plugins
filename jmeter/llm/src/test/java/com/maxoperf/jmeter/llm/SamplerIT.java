package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.threads.JMeterVariables;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real HTTP: the testkit mock server, plus a local server for what it does not script. */
class SamplerIT {
    private static final String KEY = "sk-SENTINEL-7f3a9c";
    private static final String TESTKIT = "http://localhost:" + System.getenv("TESTKIT_HTTP_PORT");
    private static final String[] VARIABLES = {
        "llm_ttft_ms", "llm_input_tokens", "llm_output_tokens",
        "llm_inter_token_latency_ms", "llm_output_tokens_per_second",
    };
    private static final CopyOnWriteArrayList<String> SEEN = new CopyOnWriteArrayList<>();
    private static HttpServer server;
    private static String local;
    private JMeterVariables variables;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", SamplerIT::handle);
        server.start();
        local = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void setUp() {
        variables = JMeterSupport.newVariables();
        for (String name : VARIABLES) {
            variables.put(name, "stale");
        }
    }

    /** First path segment picks the behaviour. The auth value is echoed back, as some providers do. */
    private static void handle(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String apiKey = exchange.getRequestHeaders().getFirst("x-api-key");
        String echo = String.valueOf(auth != null ? auth : apiKey);
        SEEN.add(exchange.getRequestURI().getPath() + " " + auth + " " + apiKey + " "
                + exchange.getRequestHeaders().getFirst("anthropic-version") + " "
                + exchange.getRequestHeaders().getFirst("Accept-Encoding"));
        exchange.getRequestBody().readAllBytes();
        String mode = exchange.getRequestURI().getPath().split("/")[1];
        if (mode.equals("redirect")) {
            exchange.getResponseHeaders().add("Location", "/echo");
            exchange.sendResponseHeaders(302, -1);
        } else if (mode.equals("cut")) {
            // 4xx whose body is cut by the plugin's read limit in the middle of the last key
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < 20; i++) {
                body.append(KEY);
            }
            body.append("y".repeat(4096 - body.length() + 5)).append(KEY).append("tail");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
        } else if (mode.startsWith("status")) {
            String body = "bad key " + echo + " " + "x".repeat(8000);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(mode.substring(6)), bytes.length);
            exchange.getResponseBody().write(bytes);
        } else {
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            send(out, "data: {\"choices\":[{\"delta\":{\"content\":\"hi " + echo + "\"}}]}\n\n");
            if (mode.equals("stall")) {
                sleep(10_000);
            } else if (mode.equals("errorevent")) {
                send(out, "data: {\"error\":{\"message\":\"nope " + echo + "\"}}\n\n");
            } else {
                send(out, "data: [DONE]\n\n");
                if (mode.equals("linger")) {
                    sleep(10_000);
                }
            }
        }
        exchange.close();
    }

    private static void send(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String base(String provider) {
        return TESTKIT + ("openai".equals(provider) ? "/openai/v1" : "/anthropic");
    }

    private static SampleResult run(LlmStreamingSampler sampler) {
        try {
            return sampler.sample(null);
        } finally {
            sampler.threadFinished();
        }
    }

    private void assertFailed(SampleResult result, String code) {
        assertEquals(code, result.getResponseCode(), result.getResponseDataAsString());
        assertEquals(code, result.getResponseMessage());
        assertFalse(result.isSuccessful());
        assertEquals(0, result.getLatency());
        assertNull(LlmStreamingSampler.LAST_WITH_TTFT.get());
        assertNoVariables();
    }

    private void assertNoVariables() {
        for (String name : VARIABLES) {
            assertNull(variables.get(name), name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic"})
    void success(String provider) {
        LlmStreamingSampler sampler = JMeterSupport.sampler(provider, base(provider) + "/", "mock-ok");
        sampler.setApiKey(KEY);
        SampleResult first = sampler.sample(null);
        SampleResult result = sampler.sample(null); // same client, reused connection
        assertEquals(result, LlmStreamingSampler.LAST_WITH_TTFT.get());
        assertEquals(SampleResult.class, result.getClass(), "JMeter's XML writer needs the exact class");
        sampler.threadFinished();

        assertTrue(first.isSuccessful());
        assertEquals("200", result.getResponseCode(), result.getResponseDataAsString());
        assertEquals("OK", result.getResponseMessage());
        assertTrue(result.isSuccessful());
        assertEquals("chat", result.getSampleLabel());
        assertEquals("t0 t1 t2 t3 t4 ", result.getResponseDataAsString());
        assertEquals("text/plain", result.getContentType());
        assertTrue(result.getLatency() >= 150 && result.getLatency() <= 1500, "ttft " + result.getLatency());
        assertTrue(result.getTime() >= result.getLatency() + 150, "time " + result.getTime());
        assertTrue(result.getBytesAsLong() > 300);
        assertEquals(Long.toString(result.getLatency()), variables.get("llm_ttft_ms"));
        assertEquals("7", variables.get("llm_input_tokens"));
        assertEquals("5", variables.get("llm_output_tokens"));
        double interToken = Double.parseDouble(variables.get("llm_inter_token_latency_ms"));
        assertTrue(interToken > 25 && interToken < 100, "itl " + interToken);
        assertEquals(5 / (result.getTime() / 1000.0),
                Double.parseDouble(variables.get("llm_output_tokens_per_second")), 1e-9);
        assertFalse(result.getRequestHeaders().contains(KEY));
        assertFalse(result.getRequestHeaders().contains("Authorization"));
        assertFalse(result.getRequestHeaders().contains("x-api-key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic"})
    void missingMetricsRemoveVariables(String provider) {
        SampleResult result = run(JMeterSupport.sampler(provider, base(provider), "mock-no-tokens"));
        assertTrue(result.isSuccessful());
        assertEquals(0, result.getLatency());
        assertNull(LlmStreamingSampler.LAST_WITH_TTFT.get());
        assertNoVariables();

        result = run(JMeterSupport.sampler(provider, base(provider), "mock-no-usage"));
        assertTrue(result.isSuccessful());
        assertNotNull(variables.get("llm_ttft_ms"));
        assertNull(variables.get("llm_output_tokens"));
        assertNull(variables.get("llm_inter_token_latency_ms"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic"})
    void failures(String provider) {
        SampleResult http = run(JMeterSupport.sampler(provider, base(provider), "mock-http-500"));
        assertFailed(http, "http_500");
        assertTrue(http.getResponseDataAsString().contains("mock failure"));

        SampleResult event = run(JMeterSupport.sampler(provider, base(provider), "mock-error-event"));
        assertFailed(event, "provider_error");
        assertTrue(event.getResponseDataAsString().contains("mock failure"));

        assertFailed(run(JMeterSupport.sampler(provider, base(provider), "mock-truncated")), "stream_truncated");

        LlmStreamingSampler hang = JMeterSupport.sampler(provider, base(provider), "mock-hang");
        hang.setTimeoutSeconds("2");
        long start = System.currentTimeMillis();
        assertFailed(run(hang), "timeout");
        assertTrue(System.currentTimeMillis() - start < 4000);

        assertFailed(run(JMeterSupport.sampler(provider, "http://127.0.0.1:1", "mock-ok")), "connect_error");
    }

    @Test
    void connectTimeout() {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", "http://10.255.255.1/v1", "mock-ok");
        sampler.setTimeoutSeconds("2");
        long start = System.currentTimeMillis();
        assertFailed(run(sampler), "timeout");
        assertTrue(System.currentTimeMillis() - start < 4000);
    }

    @Test
    void totalTimeoutAfterTheFirstToken() {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", local + "/stall", "m");
        sampler.setTimeoutSeconds("1");
        long start = System.currentTimeMillis();
        SampleResult result = run(sampler);
        assertFailed(result, "timeout");
        assertTrue(System.currentTimeMillis() - start < 3000);
    }

    @Test
    void redirectsAreNotFollowed() {
        assertFailed(run(JMeterSupport.sampler("openai", local + "/redirect", "m")), "http_302");
    }

    @Test
    void headersPerProviderAndNoCompression() {
        for (String provider : new String[] {"openai", "anthropic"}) {
            SEEN.clear();
            LlmStreamingSampler sampler = JMeterSupport.sampler(provider, local + "/echo", "m");
            sampler.setApiKey(" " + KEY + " ");
            run(sampler);
            assertEquals("openai".equals(provider)
                    ? "/echo/chat/completions Bearer " + KEY + " null null null"
                    : "/echo/v1/messages null " + KEY + " 2023-06-01 null", SEEN.get(0));
        }
    }

    @Test
    void keyIsRedactedEverywhere() {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured));
        System.setErr(new PrintStream(captured));
        try {
            for (String mode : new String[] {"status401", "status500", "errorevent", "echo", "stall"}) {
                LlmStreamingSampler sampler = JMeterSupport.sampler("openai", local + "/" + mode, "m");
                sampler.setApiKey(KEY);
                sampler.setTimeoutSeconds("1");
                sampler.setExtraBody("{\"user\":\"" + KEY + "\"}");
                SampleResult result = run(sampler);
                String fields = String.join("\n", result.getResponseDataAsString(), result.getResponseMessage(),
                        result.getResponseCode(), result.getSamplerData(), result.getRequestHeaders(),
                        result.getResponseHeaders(), variables.entrySet().toString());
                assertFalse(fields.contains("SENTINEL"), mode + ": " + fields);
                assertTrue(result.getResponseData().length <= 4096, mode);
                if (!mode.equals("stall")) {
                    assertTrue(result.getResponseDataAsString().contains("***"), mode);
                }
            }
            LlmStreamingSampler bad = JMeterSupport.sampler("openai", local, "m");
            bad.setApiKey(KEY);
            bad.setMessages(KEY);
            assertFalse(run(bad).getResponseDataAsString().contains("SENTINEL"));
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        assertFalse(new String(captured.toByteArray(), StandardCharsets.UTF_8).contains("SENTINEL"));
    }

    @Test
    void shortKeysAreNotRedacted() {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", local + "/echo", "m");
        sampler.setApiKey("1234567");
        assertEquals("hi Bearer 1234567", run(sampler).getResponseDataAsString());
        sampler.setApiKey("12345678");
        assertEquals("hi Bearer ***", run(sampler).getResponseDataAsString());
        sampler.threadFinished();
    }

    @Test
    void aKeyCutAtTheErrorBodyReadLimitDoesNotLeak() {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", local + "/cut", "m");
        sampler.setApiKey(KEY);
        SampleResult result = run(sampler);
        assertFailed(result, "http_400");
        assertTrue(result.getResponseDataAsString().startsWith("***"));
        assertFalse(result.getResponseDataAsString().contains("sk-"), result.getResponseDataAsString());
    }

    @Test
    void aStreamLeftOpenAfterTheEndMarkerDoesNotHoldTheThread() {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", local + "/linger", "m");
        sampler.setTimeoutSeconds("8");
        long start = System.currentTimeMillis();
        SampleResult result = run(sampler);
        long took = System.currentTimeMillis() - start;
        sampler.threadFinished();
        assertTrue(result.isSuccessful(), result.getResponseCode());
        // The server holds the stream for 10 s and the request timeout is 8 s: anything well under
        // that proves the 1 s drain gave up. The margin absorbs a slow shared CI runner.
        assertTrue(took < 5000, "returned after " + took);
    }

    @Test
    void interruptDuringTestStopRecordsNothing() throws InterruptedException {
        long start = System.currentTimeMillis();
        assertNull(interrupted(true));
        assertTrue(System.currentTimeMillis() - start < 2500);
        assertNoVariables();
    }

    @Test
    void interruptBySampleTimeoutRecordsTimeout() throws InterruptedException {
        long start = System.currentTimeMillis();
        SampleResult result = interrupted(false);
        assertTrue(System.currentTimeMillis() - start < 2500);
        assertFailed(result, "timeout");
    }

    /** Interrupts a hanging call after 500 ms, with or without interrupting the Java thread too. */
    private SampleResult interrupted(boolean testStop) throws InterruptedException {
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", base("openai"), "mock-hang");
        AtomicReference<SampleResult> result = new AtomicReference<>(new SampleResult());
        Thread thread = new Thread(() -> {
            org.apache.jmeter.threads.JMeterContextService.getContext().setVariables(variables);
            result.set(run(sampler));
        });
        thread.start();
        Thread.sleep(500);
        assertTrue(sampler.interrupt());
        if (testStop) {
            thread.interrupt();
        }
        thread.join(2000);
        assertFalse(thread.isAlive());
        return result.get();
    }
}
