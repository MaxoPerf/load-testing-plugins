package com.maxoperf.jmeter.oauth2;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.TreeMap;

/** Identifies one shared token. Secrets (and extra parameters) are only kept as SHA-256. */
final class CacheKey {
    private final List<String> fields;
    /** Who is asking, for messages. Not part of the identity: elements may share a key. */
    final String refName;

    private CacheKey(String refName, String... fields) {
        this.refName = refName;
        this.fields = Arrays.asList(fields);
    }

    /** {@code s} holds the configured values, so a rotated refresh token never moves the key. */
    static CacheKey of(OAuth2Settings s) {
        // A human's login belongs to its element: another element may be logged in by someone else.
        boolean login = s.grantType.equals(OAuth2Settings.INTERACTIVE) || s.grantType.equals(OAuth2Settings.DEVICE);
        return new CacheKey(s.refName, login ? s.refName : "", login ? s.authorizationUrl : "", s.tokenUrl, s.grantType, s.clientId, s.clientAuth, s.scope, s.audience, s.username,
                hash(new TreeMap<>(s.extraParams).toString()), hash(s.clientSecret), hash(s.password),
                hash(s.refreshToken));
    }

    private static String hash(String value) {
        return Base64.getEncoder().encodeToString(Pkce.sha256(value));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CacheKey && fields.equals(((CacheKey) other).fields);
    }

    @Override
    public int hashCode() {
        return fields.hashCode();
    }

    @Override
    public String toString() {
        return "CacheKey" + fields;
    }
}
