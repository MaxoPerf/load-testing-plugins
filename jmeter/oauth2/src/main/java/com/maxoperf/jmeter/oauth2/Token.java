package com.maxoperf.jmeter.oauth2;

/** An access token with its refresh and expiry instants (epoch milliseconds). */
final class Token {
    final String accessToken;
    final String refreshToken;
    final long expiresAtMs;
    final long refreshAtMs;

    Token(String accessToken, String refreshToken, long expiresAtMs, long refreshAtMs) {
        this.accessToken = accessToken;
        this.refreshToken = refreshToken;
        this.expiresAtMs = expiresAtMs;
        this.refreshAtMs = refreshAtMs;
    }

    /** @param expiresIn lifetime in seconds, negative when the server sent none */
    static Token of(String accessToken, String refreshToken, long expiresIn, long nowMs) {
        if (expiresIn < 0) {
            return new Token(accessToken, refreshToken, Long.MAX_VALUE, Long.MAX_VALUE);
        }
        long seconds = Math.min(expiresIn, 10_000_000_000L);
        long expiresAt = nowMs + seconds * 1000;
        return new Token(accessToken, refreshToken, expiresAt, expiresAt - refreshMarginSeconds(seconds) * 1000);
    }

    static long refreshMarginSeconds(long expiresIn) {
        return Math.max(10, Math.min(60, expiresIn / 10));
    }

    Token withRefreshToken(String fallback) {
        return refreshToken != null ? this : new Token(accessToken, fallback, expiresAtMs, refreshAtMs);
    }
}
