package com.maxoperf.jmeter.oauth2;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** PKCE (RFC 7636, S256) and the authorization-code URLs. */
final class Pkce {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Pkce() {
    }

    /** 43 URL-safe characters: a code verifier or a {@code state}. */
    static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String challenge(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
    }

    static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String authorizationUrl(OAuth2Settings s, String redirectUri, String state, String verifier) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", s.clientId);
        params.put("redirect_uri", redirectUri);
        params.put("state", state);
        params.put("code_challenge", challenge(verifier));
        params.put("code_challenge_method", "S256");
        if (!s.scope.isEmpty()) {
            params.put("scope", s.scope);
        }
        if (!s.audience.isEmpty()) {
            params.put("audience", s.audience);
        }
        s.extraParams.forEach(params::putIfAbsent);
        return s.authorizationUrl + (s.authorizationUrl.contains("?") ? "&" : "?") + params.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
    }

    /** Query parameters of a redirect URL; unparseable pairs are skipped. */
    static Map<String, String> query(String url) {
        Map<String, String> params = new LinkedHashMap<>();
        String rest = url.substring(url.indexOf('?') + 1);
        int fragment = rest.indexOf('#');
        for (String pair : (fragment < 0 ? rest : rest.substring(0, fragment)).split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                try {
                    params.put(URLDecoder.decode(pair.substring(0, equals), "UTF-8"),
                            URLDecoder.decode(pair.substring(equals + 1), "UTF-8"));
                } catch (UnsupportedEncodingException | IllegalArgumentException e) {
                    // not an OAuth parameter we could use
                }
            }
        }
        return params;
    }

    /** The authorization_code grant parameters, after the caller checked {@code state}. */
    static Map<String, String> codeGrant(OAuth2Settings s, Map<String, String> redirect, String redirectUri,
            String verifier) throws OAuth2Exception {
        String code = redirect.get("code");
        if (code == null) {
            throw new OAuth2Exception(s.refName, 0, redirect.getOrDefault("error", "missing_code"));
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("grant_type", "authorization_code");
        params.put("code", code);
        params.put("redirect_uri", redirectUri);
        params.put("code_verifier", verifier);
        return params;
    }
}
