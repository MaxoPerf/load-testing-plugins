package com.maxoperf.jmeter.oauth2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.http.NameValuePair;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.NoConnectionReuseStrategy;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.message.BasicNameValuePair;
import org.apache.http.util.EntityUtils;

/** Form POSTs to the identity server. TLS verification and JVM proxy/truststore settings apply. */
final class TokenClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final ScheduledThreadPoolExecutor WATCHDOG = watchdog();

    private final CloseableHttpClient http;
    private final int timeoutMs;

    private static ScheduledThreadPoolExecutor watchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "maxoperf-oauth2-timeout");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /** @param timeoutMs connect and read timeout, and the deadline of a whole request */
    TokenClient(int timeoutMs) {
        this.timeoutMs = timeoutMs;
        http = HttpClients.custom()
                .useSystemProperties()
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                // token requests are rare: a fresh connection each time never meets a stale one
                .setConnectionReuseStrategy(NoConnectionReuseStrategy.INSTANCE)
                .setMaxConnPerRoute(200)
                .setMaxConnTotal(200)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(timeoutMs)
                        .setSocketTimeout(timeoutMs)
                        .setConnectionRequestTimeout(timeoutMs)
                        .setCookieSpec(CookieSpecs.IGNORE_COOKIES)
                        .build())
                .build();
    }

    /** Runs one token request; {@code grantParams} holds {@code grant_type} and the grant's own values. */
    Token request(OAuth2Settings s, Map<String, String> grantParams) throws OAuth2Exception {
        Map<String, String> params = new LinkedHashMap<>(grantParams);
        String grant = params.get("grant_type");
        // A renewal sends no scope: that keeps what was originally granted.
        boolean sendsScope = OAuth2Settings.CLIENT_CREDENTIALS.equals(grant)
                || OAuth2Settings.PASSWORD.equals(grant)
                || (OAuth2Settings.REFRESH_TOKEN.equals(grant) && s.grantType.equals(grant));
        if (sendsScope && !s.scope.isEmpty()) {
            params.put("scope", s.scope);
        }
        long started = System.currentTimeMillis();
        JsonNode body = post(s, s.tokenUrl, params);
        String access = body.path("access_token").asText("");
        if (access.isEmpty()) {
            throw new OAuth2Exception(s.refName, 200, "invalid_response");
        }
        String refresh = body.path("refresh_token").asText("");
        return Token.of(access, refresh.isEmpty() ? null : refresh, body.path("expires_in").asLong(-1), started);
    }

    /** POSTs with client authentication, audience and extra parameters; returns the JSON of a 200. */
    JsonNode post(OAuth2Settings s, String url, Map<String, String> grantParams) throws OAuth2Exception {
        Map<String, String> params = new LinkedHashMap<>(grantParams);
        if (!s.audience.isEmpty()) {
            params.put("audience", s.audience);
        }
        s.extraParams.forEach(params::putIfAbsent);
        int status;
        String text;
        // The socket timeout restarts on every byte: only this bounds the whole request.
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> deadline = null;
        try {
            HttpPost post = new HttpPost(url);
            post.setHeader("Accept", "application/json");
            if (s.clientSecret.isEmpty()) {
                params.put("client_id", s.clientId);
            } else if (s.clientAuth.equals("post")) {
                params.put("client_id", s.clientId);
                params.put("client_secret", s.clientSecret);
            } else {
                // RFC 6749 2.3.1: form-encode both parts before base64
                String pair = Pkce.encode(s.clientId) + ":" + Pkce.encode(s.clientSecret);
                post.setHeader("Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
            }
            List<NameValuePair> form = new ArrayList<>();
            params.forEach((name, value) -> form.add(new BasicNameValuePair(name, value)));
            post.setEntity(new UrlEncodedFormEntity(form, StandardCharsets.UTF_8));
            deadline = WATCHDOG.schedule(() -> {
                expired.set(true);
                post.abort();
            }, timeoutMs, TimeUnit.MILLISECONDS);
            try (CloseableHttpResponse response = http.execute(post)) {
                status = response.getStatusLine().getStatusCode();
                text = response.getEntity() == null ? ""
                        : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            }
        } catch (InterruptedIOException e) { // connect and read timeouts
            throw new OAuth2Exception(s.refName, "timeout", "", e);
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            throw new OAuth2Exception(s.refName, expired.get() ? "timeout" : "connect_error", "", e);
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
        }
        if (expired.get()) { // the abort can look like a clean end of the body
            throw new OAuth2Exception(s.refName, "timeout", "");
        }
        JsonNode body;
        try {
            body = JSON.readTree(text);
        } catch (IOException e) { // the parser message quotes the body: do not keep it
            body = null;
        }
        if (status != 200) {
            throw new OAuth2Exception(s.refName, status, body == null ? "" : body.path("error").asText(""));
        }
        if (body == null || !body.isObject()) {
            throw new OAuth2Exception(s.refName, status, "invalid_response");
        }
        return body;
    }
}
