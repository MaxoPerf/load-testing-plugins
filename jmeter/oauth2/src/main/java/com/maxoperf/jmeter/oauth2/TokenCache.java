package com.maxoperf.jmeter.oauth2;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tokens by key: one fetch in flight per key, failures remembered for 5 s. */
final class TokenCache {
    static final long FAILURE_MS = 5000;
    private static final Logger LOG = LoggerFactory.getLogger(TokenCache.class);

    /** Obtains the first token. */
    interface Supplier<T> {
        T get() throws OAuth2Exception;
    }

    /** Replaces a token that is due for refresh. */
    interface Function<T, R> {
        R apply(T old) throws OAuth2Exception;
    }

    private static final class Entry {
        final ReentrantLock lock = new ReentrantLock();
        volatile Token token;
        volatile OAuth2Exception failure;
        volatile long failedUntilMs;
    }

    private final Map<CacheKey, Entry> entries = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    /** Longer than the two requests a refresh can make, each bounded by the client's 30 s deadline. */
    long lockWaitMs = 65_000;

    TokenCache(LongSupplier clock) {
        this.clock = clock;
    }

    void seed(CacheKey key, Token token) {
        Entry entry = entry(key);
        entry.token = token;
        entry.failure = null;
    }

    void clear() {
        entries.clear();
    }

    private Entry entry(CacheKey key) {
        return entries.computeIfAbsent(key, k -> new Entry());
    }

    private boolean fresh(Token token) {
        return token != null && clock.getAsLong() < token.refreshAtMs;
    }

    private boolean usable(Token token) {
        return token != null && clock.getAsLong() < token.expiresAtMs;
    }

    private void await(ReentrantLock lock, String refName) throws OAuth2Exception {
        try {
            if (!lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)) {
                throw new OAuth2Exception(refName, "timeout", "");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OAuth2Exception(refName, 0, "interrupted");
        }
    }

    String accessToken(CacheKey key, Supplier<Token> initial, Function<Token, Token> renew) throws OAuth2Exception {
        Entry entry = entry(key);
        Token token = entry.token;
        if (fresh(token)) {
            return token.accessToken;
        }
        if (!entry.lock.tryLock()) {
            if (usable(token)) { // someone else is refreshing
                return token.accessToken;
            }
            await(entry.lock, key.refName);
        }
        try {
            token = entry.token;
            if (fresh(token)) {
                return token.accessToken;
            }
            OAuth2Exception failure = entry.failure;
            if (failure == null || clock.getAsLong() >= entry.failedUntilMs) {
                try {
                    Token next = token == null ? initial.get() : renew.apply(token);
                    entry.token = next;
                    entry.failure = null;
                    return next.accessToken;
                } catch (OAuth2Exception e) {
                    entry.failure = failure = e;
                    entry.failedUntilMs = clock.getAsLong() + FAILURE_MS;
                    if (usable(token)) {
                        LOG.warn("{} (still using the unexpired token)", e.getMessage());
                    }
                }
            }
            if (usable(token)) {
                return token.accessToken;
            }
            throw failure;
        } finally {
            entry.lock.unlock();
        }
    }
}
