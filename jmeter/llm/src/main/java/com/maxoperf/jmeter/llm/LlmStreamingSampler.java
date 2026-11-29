package com.maxoperf.jmeter.llm;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.apache.jmeter.samplers.AbstractSampler;
import org.apache.jmeter.samplers.Entry;
import org.apache.jmeter.samplers.Interruptible;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.testbeans.TestBean;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.testelement.ThreadListener;

/**
 * One streaming LLM call per sample: time = send to end marker, Latency = time to first token.
 * Metrics are taken from the stream as reported and never estimated.
 */
public class LlmStreamingSampler extends AbstractSampler
        implements TestBean, ThreadListener, Interruptible {
    private static final long serialVersionUID = 1L;
    private static final int MAX_ERROR_BYTES = 4096;
    /** Shorter keys are placeholders; replacing them would corrupt ordinary output. */
    private static final int MIN_REDACTED_KEY = 8;
    private static final long DRAIN_MS = 1000;
    private static final String[] VARIABLES = {
        "llm_ttft_ms", "llm_input_tokens", "llm_output_tokens",
        "llm_inter_token_latency_ms", "llm_output_tokens_per_second",
    };
    private static final ScheduledThreadPoolExecutor WATCHDOG = watchdog();
    /**
     * This thread's last successful call that had a first token, for {@link LlmTtftResultSampler}.
     * The result stays a plain SampleResult: JMeter's XML writer does not understand subclasses.
     */
    static final ThreadLocal<SampleResult> LAST_WITH_TTFT = new ThreadLocal<>();

    private String provider;
    private String baseUrl;
    private String apiKey;
    private String model;
    private String messages;
    private String extraBody;
    private String timeoutSeconds;
    private boolean includeUsage = true;

    private transient CloseableHttpClient client;
    private transient volatile HttpPost current;
    private transient volatile boolean interrupted;

    private static ScheduledThreadPoolExecutor watchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "maxoperf-llm-timeout");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    @Override
    public SampleResult sample(Entry entry) {
        interrupted = false;
        LAST_WITH_TTFT.remove();
        SampleResult result = new SampleResult();
        result.setSampleLabel(getName());
        String key = trimmed(apiKey);
        String providerName = trimmed(provider).isEmpty() ? "openai" : trimmed(provider);

        HttpPost post;
        long timeoutMs;
        try {
            // A missing boolean property reaches the setter as false: read the property instead.
            String body = RequestBuilder.build(providerName, model, messages, extraBody,
                    getPropertyAsBoolean("includeUsage", true)).toString();
            timeoutMs = timeoutMillis();
            post = request(providerName, key, body);
            result.setSamplerData(redact("POST " + post.getURI() + "\n\n" + body, key));
            result.setRequestHeaders(redact(headersWithoutAuth(post), key));
        } catch (IllegalArgumentException e) {
            result.sampleStart();
            result.sampleEnd();
            return fail(result, "config_error", String.valueOf(e.getMessage()), key);
        }
        return execute(result, post, providerName, key, timeoutMs);
    }

    private SampleResult execute(SampleResult result, HttpPost post, String providerName,
                                 String key, long timeoutMs) {
        int millis = (int) Math.min(timeoutMs, Integer.MAX_VALUE);
        post.setConfig(RequestConfig.custom().setConnectTimeout(millis).setSocketTimeout(millis).build());
        if (client == null) {
            client = HttpClients.custom().useSystemProperties().disableContentCompression()
                    .disableAutomaticRetries().disableRedirectHandling().build();
        }
        LlmStreamParser parser = new LlmStreamParser(providerName, System::nanoTime);
        AtomicBoolean timedOut = new AtomicBoolean();
        long[] received = new long[1];
        current = post;
        ScheduledFuture<?> abort = WATCHDOG.schedule(() -> {
            timedOut.set(true);
            post.abort();
        }, timeoutMs, TimeUnit.MILLISECONDS);

        String code = null;
        String errorData = "";
        boolean headers = false;
        result.sampleStart();
        try (CloseableHttpResponse response = client.execute(post)) {
            headers = true;
            int status = response.getStatusLine().getStatusCode();
            HttpEntity entity = response.getEntity();
            if (status / 100 != 2) {
                code = "http_" + status;
                errorData = readError(entity, key);
                result.sampleEnd();
            } else {
                if (entity != null) {
                    read(entity.getContent(), parser, result, received);
                }
                result.sampleEnd();
                if (parser.isComplete()) {
                    drain(post, entity);
                } else {
                    post.abort(); // do not drain a broken stream
                }
            }
        } catch (IOException e) {
            if (result.getEndTime() == 0) {
                result.sampleEnd();
                if (timedOut.get() || interrupted
                        || e instanceof ConnectTimeoutException || e instanceof SocketTimeoutException) {
                    code = "timeout";
                } else {
                    code = headers ? "stream_truncated" : "connect_error";
                }
            } // else: only closing the response failed, the outcome is already known
        } catch (RuntimeException e) {
            // e.g. an aborted connection surfacing as IllegalStateException
            if (result.getEndTime() == 0) {
                result.sampleEnd();
                code = timedOut.get() || interrupted ? "timeout"
                        : headers ? "stream_truncated" : "connect_error";
            }
        } finally {
            abort.cancel(false);
            current = null;
        }
        // getBytes() ignores setBytes() once there is response data, unless the body size is set.
        result.setBytes(received[0]);
        result.setBodySize(received[0]);

        LlmMetrics metrics = parser.finish(result.getTime());
        if (code == null) {
            code = metrics.errorCode;
        }
        if ("provider_error".equals(code)) {
            errorData = parser.errorBody();
        } else if ("stream_truncated".equals(code) && (timedOut.get() || interrupted)) {
            code = "timeout"; // the abort ended the stream with a clean EOF
        }
        if (code != null) {
            if (interrupted && stoppedByTest()) {
                removeVariables();
                return null;
            }
            return fail(result, code, errorData, key);
        }
        result.setSuccessful(true);
        result.setResponseCode("200");
        result.setResponseMessage("OK");
        setData(result, redact(metrics.content, key));
        setVariables(result, parser.hasToken(), metrics);
        if (parser.hasToken()) {
            LAST_WITH_TTFT.set(result);
        }
        return result;
    }

    /** Reads lines until the end marker, an error event or EOF. */
    private static void read(InputStream stream, LlmStreamParser parser, SampleResult result,
                             long[] received) throws IOException {
        InputStream counting = new FilterInputStream(stream) {
            @Override
            public int read() throws IOException {
                int b = super.read();
                received[0] += b < 0 ? 0 : 1;
                return b;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int n = super.read(buffer, offset, length);
                received[0] += Math.max(n, 0);
                return n;
            }
        };
        // Not closed here: closing an unfinished chunked stream would block while draining it.
        BufferedReader reader = new BufferedReader(new InputStreamReader(counting, StandardCharsets.UTF_8));
        String line;
        while (!parser.isComplete() && parser.errorBody() == null && (line = reader.readLine()) != null) {
            if (parser.feedLine(line)) {
                result.latencyEnd();
            }
        }
    }

    /**
     * Reads the rest of a finished response so the connection can be reused. A server that leaves the
     * stream open gets its connection dropped instead of holding the thread.
     */
    private static void drain(HttpPost post, HttpEntity entity) {
        ScheduledFuture<?> abort = WATCHDOG.schedule(post::abort, DRAIN_MS, TimeUnit.MILLISECONDS);
        try {
            EntityUtils.consumeQuietly(entity);
        } finally {
            abort.cancel(false);
        }
    }

    /**
     * Stop-now and Shutdown call interrupt() and then interrupt the Java thread; the Sample Timeout
     * element only calls interrupt(). JMeter has no public "is stopping" flag.
     */
    private static boolean stoppedByTest() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
        return Thread.currentThread().isInterrupted();
    }

    private HttpPost request(String providerName, String key, String body) {
        String base = trimmed(baseUrl);
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        boolean anthropic = "anthropic".equals(providerName);
        URI uri = URI.create(base + (anthropic ? "/v1/messages" : "/chat/completions"));
        if (uri.getHost() == null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("baseUrl must be an http(s) URL");
        }
        if (key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("apiKey contains a line break");
        }
        HttpPost post = new HttpPost(uri);
        post.setHeader("Accept", "text/event-stream");
        if (anthropic) {
            post.setHeader("anthropic-version", "2023-06-01");
        }
        if (!key.isEmpty()) {
            post.setHeader(anthropic ? "x-api-key" : "Authorization", anthropic ? key : "Bearer " + key);
        }
        post.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
        return post;
    }

    private static String headersWithoutAuth(HttpPost post) {
        StringBuilder headers = new StringBuilder("Content-Type: application/json\n");
        for (Header header : post.getAllHeaders()) {
            if (!"Authorization".equals(header.getName()) && !"x-api-key".equals(header.getName())) {
                headers.append(header.getName()).append(": ").append(header.getValue()).append('\n');
            }
        }
        return headers.toString();
    }

    private long timeoutMillis() {
        String value = trimmed(timeoutSeconds);
        double seconds = value.isEmpty() ? 120 : Double.parseDouble(value);
        if (!(seconds >= 0.001)) {
            throw new IllegalArgumentException("timeoutSeconds must be a positive number");
        }
        return (long) (seconds * 1000);
    }

    /** At most 4 KiB of the provider's error body, with the key removed before cutting. */
    private static String readError(HttpEntity entity, String key) {
        if (entity == null) {
            return "";
        }
        byte[] buffer = new byte[MAX_ERROR_BYTES + key.getBytes(StandardCharsets.UTF_8).length];
        int size = 0;
        boolean whole = false;
        try {
            InputStream in = entity.getContent();
            while (!whole && size < buffer.length) {
                int n = in.read(buffer, size, buffer.length - size);
                whole = n < 0;
                size += Math.max(n, 0);
            }
        } catch (IOException e) {
            // the status code is the result; keep whatever part of the body arrived
        }
        String text = redact(new String(buffer, 0, size, StandardCharsets.UTF_8), key);
        // A body cut off here or by the server may end in part of the key, which redact cannot match.
        return whole ? text : text.substring(0, Math.max(0, text.length() - key.length()));
    }

    private SampleResult fail(SampleResult result, String code, String data, String key) {
        result.setLatency(0); // a failed call records only its duration and code
        result.setSuccessful(false);
        result.setResponseCode(code);
        result.setResponseMessage(code);
        byte[] bytes = redact(data, key).getBytes(StandardCharsets.UTF_8);
        setData(result, new String(
                Arrays.copyOf(bytes, Math.min(bytes.length, MAX_ERROR_BYTES)), StandardCharsets.UTF_8));
        removeVariables();
        return result;
    }

    private static void setData(SampleResult result, String text) {
        result.setDataType(SampleResult.TEXT);
        result.setContentType("text/plain");
        result.setDataEncoding(StandardCharsets.UTF_8.name());
        result.setResponseData(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void setVariables(SampleResult result, boolean ttft, LlmMetrics metrics) {
        Object[] values = {
            ttft ? result.getLatency() : null, metrics.inputTokens, metrics.outputTokens,
            metrics.interTokenLatencyMs, metrics.outputTokensPerSecond,
        };
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        if (variables == null) {
            return;
        }
        for (int i = 0; i < VARIABLES.length; i++) {
            if (values[i] == null) {
                variables.remove(VARIABLES[i]);
            } else if (values[i] instanceof Double) {
                variables.put(VARIABLES[i], BigDecimal.valueOf((Double) values[i]).toPlainString());
            } else {
                variables.put(VARIABLES[i], values[i].toString());
            }
        }
    }

    private static void removeVariables() {
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        if (variables != null) {
            for (String name : VARIABLES) {
                variables.remove(name);
            }
        }
    }

    private static String redact(String text, String key) {
        return text == null ? "" : key.length() < MIN_REDACTED_KEY ? text : text.replace(key, "***");
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    @Override
    public boolean interrupt() {
        HttpPost post = current;
        if (post == null) {
            return false;
        }
        interrupted = true;
        post.abort();
        return true;
    }

    @Override
    public void threadStarted() {
        // the client is created on first use
    }

    @Override
    public void threadFinished() {
        LAST_WITH_TTFT.remove();
        if (client != null) {
            try {
                client.close();
            } catch (IOException e) {
                // nothing left to report to: the thread is ending
            }
            client = null;
        }
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getMessages() {
        return messages;
    }

    public void setMessages(String messages) {
        this.messages = messages;
    }

    public String getExtraBody() {
        return extraBody;
    }

    public void setExtraBody(String extraBody) {
        this.extraBody = extraBody;
    }

    public String getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(String timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public boolean isIncludeUsage() {
        return includeUsage;
    }

    public void setIncludeUsage(boolean includeUsage) {
        this.includeUsage = includeUsage;
    }
}
