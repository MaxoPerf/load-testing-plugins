package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TokenCacheTest {
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final TokenCache cache = new TokenCache(now::get);
    private final AtomicInteger initial = new AtomicInteger();
    private final AtomicInteger renewed = new AtomicInteger();
    private final CacheKey key = CacheKey.of(Support.settings("http://x/token"));
    private long lifetime = 100;
    private OAuth2Exception failWith;

    private String get() throws OAuth2Exception {
        return cache.accessToken(key, () -> next("i" + initial.incrementAndGet()),
                old -> next("r" + renewed.incrementAndGet()));
    }

    private Token next(String name) throws OAuth2Exception {
        if (failWith != null) {
            throw failWith;
        }
        return Token.of(name, "rt", lifetime, now.get());
    }

    @Test
    void marginAndExpiry() throws Exception {
        long[][] margins = {{5, 10}, {12, 10}, {100, 10}, {600, 60}, {3600, 60}, {300, 30}};
        for (long[] m : margins) {
            assertEquals(m[1], Token.refreshMarginSeconds(m[0]), "expires_in " + m[0]);
        }
        assertEquals("i1", get());
        now.addAndGet(89_999);
        assertEquals("i1", get());
        now.addAndGet(1);
        assertEquals("r1", get());
        lifetime = 5; // 10 s or less: refetched on every use
        now.addAndGet(100_000);
        assertEquals("r2", get());
        assertEquals("r3", get());
        lifetime = -1;
        assertEquals("r4", get());
        now.addAndGet(Integer.MAX_VALUE * 1000L);
        assertEquals("r4", get());
        assertEquals(Long.MAX_VALUE, Token.of("a", null, -1, 0).expiresAtMs);
        assertEquals(1, initial.get());
    }

    @Test
    void oneFetchForManyThreadsAndOthersNotBlockedWhileRefreshing() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(200);
        try {
            CountDownLatch release = new CountDownLatch(1);
            Callable<String> cold = () -> cache.accessToken(key, () -> {
                await(release);
                return next("i" + initial.incrementAndGet());
            }, old -> next("r"));
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                results.add(pool.submit(cold));
            }
            Thread.sleep(200);
            release.countDown();
            for (Future<String> result : results) {
                assertEquals("i1", result.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, initial.get());

            now.addAndGet(95_000); // due, still valid
            CountDownLatch renewing = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            Future<String> refresher = pool.submit(() -> cache.accessToken(key, () -> next("i"), old -> {
                renewing.countDown();
                await(finish);
                return next("r" + renewed.incrementAndGet());
            }));
            await(renewing);
            assertEquals("i1", get()); // not blocked
            now.addAndGet(10_000); // old token expired: must wait for the refresh
            Future<String> waiter = pool.submit(this::get);
            assertThrows(java.util.concurrent.TimeoutException.class, () -> waiter.get(200, TimeUnit.MILLISECONDS));
            finish.countDown();
            assertEquals("r1", refresher.get(10, TimeUnit.SECONDS));
            assertEquals("r1", waiter.get(10, TimeUnit.SECONDS));
            assertEquals(1, renewed.get());
        } finally {
            pool.shutdownNow();
        }
    }

    /** A waiter for a stuck fetch gives up after a bound, and an interrupt releases it at once. */
    @Test
    void waitingForAnotherThreadsFetchIsBoundedAndInterruptible() throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            pool.submit(() -> cache.accessToken(key, () -> {
                fetching.countDown();
                await(release);
                return next("i");
            }, old -> next("r")));
            await(fetching);

            AtomicReference<String> outcome = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                try {
                    get();
                } catch (OAuth2Exception e) {
                    outcome.set(e.getMessage() + " interrupted=" + Thread.currentThread().isInterrupted());
                }
            });
            waiter.start();
            Thread.sleep(200);
            waiter.interrupt();
            waiter.join(2000);
            assertEquals("OAuth2 token error [api]: status=0 error=interrupted interrupted=true", outcome.get());

            cache.lockWaitMs = 200;
            Future<String> bounded = pool.submit(this::get);
            ExecutionException e = assertThrows(ExecutionException.class, () -> bounded.get(3, TimeUnit.SECONDS));
            assertEquals("OAuth2 token error [api]: status=timeout error=", e.getCause().getMessage());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void failuresAreCachedForFiveSecondsAndAnUnexpiredTokenStillServes() throws Exception {
        failWith = new OAuth2Exception("api", 400, "invalid_grant");
        assertSame(failWith, assertThrows(OAuth2Exception.class, this::get));
        now.addAndGet(4999);
        assertSame(failWith, assertThrows(OAuth2Exception.class, this::get));
        assertEquals(1, initial.get());
        now.addAndGet(1);
        failWith = null;
        assertEquals("i2", get());

        now.addAndGet(95_000);
        failWith = new OAuth2Exception("api", 500, "");
        assertEquals("i2", get()); // renewal failed, old one unexpired
        assertEquals("i2", get()); // within the failure window: no new request
        assertEquals(1, renewed.get());
        now.addAndGet(5000);
        assertSame(failWith, assertThrows(OAuth2Exception.class, this::get)); // now expired
        assertEquals(2, renewed.get());

        cache.seed(key, new Token("seeded", null, Long.MAX_VALUE, Long.MAX_VALUE));
        assertEquals("seeded", get());
        cache.clear();
        failWith = null;
        assertEquals("i3", get());
    }

    @Test
    void everyKeyFieldCountsAndNoSecretIsKept() throws Exception {
        List<java.util.function.Consumer<OAuth2Settings>> changes = List.of(
                s -> s.tokenUrl = "http://y/token",
                s -> s.grantType = "password",
                s -> s.clientId = "other",
                s -> s.clientAuth = "post",
                s -> s.scope = "s",
                s -> s.audience = "a",
                s -> s.username = "u",
                s -> s.extraParams = Map.of("k", "SENTINEL-extra"),
                s -> s.clientSecret = "SENTINEL-secret",
                s -> s.password = "SENTINEL-password",
                s -> s.refreshToken = "SENTINEL-refresh1",
                s -> s.refreshToken = "SENTINEL-refresh2");
        List<CacheKey> keys = new ArrayList<>();
        keys.add(key);
        for (java.util.function.Consumer<OAuth2Settings> change : changes) {
            OAuth2Settings s = Support.settings("http://x/token");
            change.accept(s);
            CacheKey changed = CacheKey.of(s);
            for (CacheKey other : keys) {
                assertNotEquals(other, changed);
            }
            keys.add(changed);
            assertEquals(changed, CacheKey.of(s));
            assertEquals(changed.hashCode(), CacheKey.of(s).hashCode());
            assertFalse(changed.toString().contains("SENTINEL"), changed.toString());
            assertFalse(changed.toString().contains("mock-secret"), changed.toString());
        }
        assertNotEquals(key, "x");
    }
}
