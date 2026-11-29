package com.maxoperf.jmeter.oauth2;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Device authorization grant (RFC 8628). */
final class DeviceLogin {
    private static final String GRANT = "urn:ietf:params:oauth:grant-type:device_code";
    private static final long MAX_BACKOFF_SECONDS = 30;

    private DeviceLogin() {
    }

    static Token run(OAuth2Settings s, TokenClient client, Consumer<String> printer) throws OAuth2Exception {
        Map<String, String> start = new LinkedHashMap<>();
        if (!s.scope.isEmpty()) {
            start.put("scope", s.scope);
        }
        JsonNode device = client.post(s, s.deviceAuthorizationUrl, start);
        Map<String, String> poll = new LinkedHashMap<>();
        poll.put("grant_type", GRANT);
        poll.put("device_code", device.path("device_code").asText(""));
        String uri = device.path("verification_uri").asText("");
        String code = device.path("user_code").asText("");
        if (poll.get("device_code").isEmpty() || uri.isEmpty() || code.isEmpty()) {
            throw new OAuth2Exception(s.refName, 200, "invalid_response");
        }
        printer.accept("Visit " + uri + " and enter code " + code);
        long interval = Math.max(1, device.path("interval").asLong(5));
        long deadline = System.currentTimeMillis() + device.path("expires_in").asLong(300) * 1000;
        long wait = interval; // longer than interval only while requests keep failing
        OAuth2Exception transientFailure = null;
        while (System.currentTimeMillis() + wait * 1000 < deadline) {
            try {
                Thread.sleep(wait * 1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new OAuth2Exception(s.refName, 0, "interrupted");
            }
            try {
                return client.request(s, poll);
            } catch (OAuth2Exception e) {
                transientFailure = null;
                if (e.error().equals("slow_down")) {
                    interval += 5;
                    wait = interval;
                } else if (e.error().equals("authorization_pending")) {
                    wait = interval;
                } else if (e.retryable()) {
                    transientFailure = e;
                    wait = Math.max(interval, Math.min(wait * 2, MAX_BACKOFF_SECONDS)); // RFC 8628 3.5
                } else {
                    throw e;
                }
            }
        }
        if (transientFailure != null) {
            throw transientFailure; // say why the login could not be checked
        }
        throw new OAuth2Exception(s.refName, 0, "expired_token");
    }
}
