package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The flows against the testkit identity server. */
class OAuth2FlowsIT {
    private static final String TOKEN_URL = Support.TESTKIT + "/oauth/token";
    private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";

    @BeforeEach
    void start() {
        Support.newVariables();
        Support.resetStats();
    }

    @AfterEach
    void end() {
        OAuth2Registry.clear();
    }

    private static OAuth2TokenConfig element(String refName, String grant) {
        OAuth2TokenConfig element = new OAuth2TokenConfig();
        element.setRefName(refName);
        element.setGrantType(grant);
        element.setTokenUrl(TOKEN_URL);
        element.setClientId("mock-client");
        element.setClientSecret("mock-secret");
        return element;
    }

    private static String subject(String refName) throws OAuth2Exception {
        return Support.subject(OAuth2Registry.token(refName, null, null));
    }

    @Test
    void machineGrantsWithBothClientAuthStylesAndAPublicClient() throws Exception {
        element("basic", "client_credentials").testStarted();
        OAuth2TokenConfig post = element("post", "client_credentials");
        post.setClientAuth("post");
        post.testStarted();
        OAuth2TokenConfig password = element("password", "password");
        password.setUsername("alice");
        password.setPassword("wonderland");
        password.testStarted();
        OAuth2TokenConfig open = element("public", "password");
        open.setClientId("mock-public");
        open.setClientSecret("");
        open.setUsername("user7");
        open.setPassword("pw7");
        open.testStarted();

        assertEquals("mock-client", subject("basic"));
        assertEquals("mock-client", subject("post"));
        assertEquals("alice", subject("password"));
        assertEquals("user7", subject("public"));
        assertEquals("user1", Support.subject(OAuth2Registry.token("password", "user1", "pw1")));
        assertEquals("user2", Support.subject(OAuth2Registry.token("password", "user2", "pw2")));
        assertEquals("alice", subject("password"));
        assertEquals(2, Support.tokenRequests("client_credentials"));
        assertEquals(4, Support.tokenRequests("password"));

        OAuth2Settings s = Support.settings(TOKEN_URL);
        s.username = "alice";
        s.password = "wonderland";
        String refreshToken = OAuth2Registry.CLIENT
                .request(s, java.util.Map.of("grant_type", "password", "username", "alice",
                        "password", "wonderland")).refreshToken;
        OAuth2TokenConfig refresh = element("refresh", "refresh_token");
        refresh.setRefreshToken(refreshToken);
        refresh.testStarted();
        assertEquals("alice", subject("refresh"));
        assertEquals(1, Support.tokenRequests("refresh_token"));
    }

    /** Configs differing only in client secret never share a token or a failure */
    @Test
    void configsDifferingOnlyInClientSecretAreSeparate() throws Exception {
        element("good", "client_credentials").testStarted();
        OAuth2TokenConfig wrong = element("wrong", "client_credentials");
        wrong.setClientSecret("not-the-secret");
        wrong.testStarted();
        assertEquals("mock-client", subject("good"));
        OAuth2Exception e = assertThrows(OAuth2Exception.class, () -> subject("wrong"));
        assertEquals("OAuth2 token error [wrong]: status=401 error=invalid_client", e.getMessage());
        assertEquals("mock-client", subject("good"));
        assertEquals(2, Support.tokenRequests("client_credentials"));
    }

    private static String refreshTokenOf(String user, String password) throws OAuth2Exception {
        return OAuth2Registry.CLIENT.request(Support.settings(TOKEN_URL),
                java.util.Map.of("grant_type", "password", "username", user, "password", password)).refreshToken;
    }

    @Test
    void configsDifferingOnlyInRefreshTokenAreSeparate() throws Exception {
        for (int i = 1; i <= 2; i++) {
            OAuth2TokenConfig element = element("user" + i, "refresh_token");
            element.setRefreshToken(refreshTokenOf("user" + i, "pw" + i));
            element.testStarted();
        }
        for (int i = 0; i < 3; i++) {
            assertEquals("user1", subject("user1"));
            assertEquals("user2", subject("user2"));
        }
        assertEquals(2, Support.tokenRequests("refresh_token"));
    }

    private static String login(String user) throws OAuth2Exception {
        String url = OAuth2Registry.authUrl("web");
        assertEquals(url, OAuth2Registry.authUrl("web"));
        String redirect = Support.login(url, user, user.replace("user", "pw"));
        String token = OAuth2Registry.exchange("web", redirect);
        assertEquals(token, OAuth2Registry.exchange("web", redirect), "idempotent");
        assertEquals(token, OAuth2Registry.token("web", null, null));
        return token;
    }

    @Test
    void scriptedPkceKeepsEachUsersToken() throws Exception {
        OAuth2TokenConfig web = element("web", "authorization_code_scripted");
        web.setAuthorizationUrl(Support.TESTKIT + "/oauth/authorize");
        web.setRedirectUri("https://example.test/callback");
        web.testStarted();

        org.apache.jmeter.threads.JMeterVariables first = Support.newVariables();
        String one = login("user1");
        Support.newVariables();
        String two = login("user2");
        assertEquals("user2", Support.subject(two));
        org.apache.jmeter.threads.JMeterContextService.getContext().setVariables(first);
        assertEquals("user1", Support.subject(OAuth2Registry.token("web", null, null)));
        assertNotEquals(one, two);
        assertEquals(2, Support.tokenRequests("authorization_code"));

        Support.newVariables();
        OAuth2Registry.authUrl("web");
        OAuth2Exception mismatch = assertThrows(OAuth2Exception.class,
                () -> OAuth2Registry.exchange("web", "https://example.test/callback?code=c&state=forged"));
        assertEquals("state_mismatch", mismatch.error());
        assertEquals(2, Support.tokenRequests("authorization_code"));
    }

    private static OAuth2Settings interactive() {
        OAuth2Settings s = Support.settings(TOKEN_URL);
        s.grantType = OAuth2Settings.INTERACTIVE;
        s.authorizationUrl = Support.TESTKIT + "/oauth/authorize";
        return s;
    }

    /** Plays the human: a few stray requests, then the login and the redirect. */
    private static Consumer<String> human(List<Integer> statuses) {
        return line -> CompletableFuture.runAsync(() -> {
            String url = Support.first("Open this URL to log in: (\\S+)", line);
            String callback = Pkce.query(url).get("redirect_uri");
            statuses.add(Support.get(callback + "?code=x&state=wrong").statusCode());
            statuses.add(Support.get(callback.replace("/callback", "/favicon.ico")).statusCode());
            statuses.add(Support.get(Support.login(url, "alice", "wonderland")).statusCode());
        });
    }

    @Test
    void interactiveLoginSeedsTheSharedCache() throws Exception {
        List<Integer> statuses = new ArrayList<>();
        OAuth2Settings s = interactive();
        s.refName = "me";
        OAuth2Registry.register(s, null, human(statuses));
        String token = OAuth2Registry.token("me", null, null);
        assertEquals("alice", Support.subject(token));
        assertEquals(token, OAuth2Registry.token("me", null, null));
        assertEquals(1, Support.tokenRequests("authorization_code"));
        for (int i = 0; i < 50 && statuses.size() < 3; i++) {
            Thread.sleep(100);
        }
        assertEquals(List.of(404, 404, 200), statuses);
    }

    @Test
    void interactiveFailuresArePermanent() throws Exception {
        OAuth2Settings late = interactive();
        late.refName = "late";
        late.interactiveTimeoutSeconds = 2;
        OAuth2Registry.register(late, null, line -> { });
        OAuth2Exception e = assertThrows(OAuth2Exception.class, () -> OAuth2Registry.token("late", null, null));
        assertEquals("OAuth2 token error [late]: status=timeout error=login_timeout", e.getMessage());

        for (String uri : new String[] {"http://0.0.0.0:0/callback", "https://127.0.0.1/callback", "::"}) {
            OAuth2Settings s = interactive();
            s.redirectUri = uri;
            assertEquals("invalid_redirect_uri", assertThrows(OAuth2Exception.class,
                    () -> LoopbackLogin.run(s, OAuth2Registry.CLIENT, line -> { })).error(), uri);
        }
        try (Support.Stub busy = new Support.Stub(r -> new String[] {"200", ""})) {
            OAuth2Settings s = interactive();
            s.redirectUri = busy.url.replace("/token", "/callback"); // port already in use
            assertEquals("listen_failed", assertThrows(OAuth2Exception.class,
                    () -> LoopbackLogin.run(s, OAuth2Registry.CLIENT, line -> { })).error());
        }
        OAuth2Settings interrupted = interactive();
        Thread.currentThread().interrupt();
        assertEquals("interrupted", assertThrows(OAuth2Exception.class,
                () -> LoopbackLogin.run(interrupted, OAuth2Registry.CLIENT, line -> { })).error());
        assertTrue(Thread.interrupted());
    }

    /** Without a refresh token an interactive login cannot be renewed */
    @Test
    void interactiveWithoutRefreshTokenFailsAfterExpiry() throws Exception {
        try (Support.Stub stub = new Support.Stub(
                r -> new String[] {"200", "{\"access_token\":\"at\",\"expires_in\":1}"})) {
            OAuth2Settings s = interactive();
            s.tokenUrl = stub.url;
            s.refName = "short";
            s.redirectUri = "http://localhost:0";
            OAuth2Registry.register(s, null, line -> CompletableFuture.runAsync(() -> {
                String url = Support.first("Open this URL to log in: (\\S+)", line);
                java.util.Map<String, String> query = Pkce.query(url);
                Support.get(query.get("redirect_uri") + "?code=c&state=" + query.get("state"));
            }));
            assertEquals("at", OAuth2Registry.token("short", null, null));
            Thread.sleep(1100);
            assertEquals("no_refresh_token", assertThrows(OAuth2Exception.class,
                    () -> OAuth2Registry.token("short", null, null)).error());
        }
    }

    private static Consumer<String> approver(AtomicInteger printed) {
        return line -> {
            printed.incrementAndGet();
            String code = Support.first("and enter code (\\S+)", line);
            CompletableFuture.delayedExecutor(1500, TimeUnit.MILLISECONDS)
                    .execute(() -> Support.post(Support.TESTKIT + "/oauth/device/approve", "user_code=" + code));
        };
    }

    private static OAuth2Settings device() {
        OAuth2Settings s = Support.settings(TOKEN_URL);
        s.grantType = OAuth2Settings.DEVICE;
        s.deviceAuthorizationUrl = Support.TESTKIT + "/oauth/device_authorization";
        return s;
    }

    @Test
    void deviceCodeApprovedAfterPending() throws Exception {
        AtomicInteger printed = new AtomicInteger();
        OAuth2Settings s = device();
        s.refName = "tv";
        s.scope = "read";
        OAuth2Registry.register(s, null, approver(printed));
        assertEquals("alice", subject("tv"));
        assertEquals(1, printed.get());
        assertTrue(Support.tokenRequests(DEVICE_GRANT) >= 2, "pending, then approved");
    }

    @Test
    void deviceSlowDownGrowsTheIntervalAndErrorsAreFinal() throws Exception {
        List<Long> polls = new ArrayList<>();
        String start = "{\"device_code\":\"d\",\"user_code\":\"U\",\"verification_uri\":\"http://v\",";
        try (Support.Stub stub = new Support.Stub(r -> {
            if (!r.body.contains("device_code")) {
                return new String[] {"200", start + "\"interval\":1,\"expires_in\":60}"};
            }
            polls.add(System.currentTimeMillis());
            return polls.size() == 1 ? new String[] {"400", "{\"error\":\"slow_down\"}"}
                    : new String[] {"400", "{\"error\":\"access_denied\"}"};
        })) {
            OAuth2Settings s = device();
            s.tokenUrl = stub.url;
            s.deviceAuthorizationUrl = stub.url;
            assertEquals("access_denied", assertThrows(OAuth2Exception.class,
                    () -> DeviceLogin.run(s, OAuth2Registry.CLIENT, line -> { })).error());
            assertEquals(2, polls.size());
            assertTrue(polls.get(1) - polls.get(0) >= 5900, "interval grew: " + (polls.get(1) - polls.get(0)));
        }
        try (Support.Stub stub = new Support.Stub(r -> r.body.contains("device_code")
                ? new String[] {"400", "{\"error\":\"authorization_pending\"}"}
                : new String[] {"200", start + "\"interval\":1,\"expires_in\":3}"})) {
            OAuth2Settings s = device();
            s.tokenUrl = stub.url;
            s.deviceAuthorizationUrl = stub.url;
            assertEquals("expired_token", assertThrows(OAuth2Exception.class,
                    () -> DeviceLogin.run(s, OAuth2Registry.CLIENT, line -> { })).error());

            Thread.currentThread().interrupt();
            assertThrows(OAuth2Exception.class, () -> DeviceLogin.run(s, OAuth2Registry.CLIENT, line -> { }));
            assertTrue(Thread.interrupted());
        }
        try (Support.Stub stub = new Support.Stub(r -> new String[] {"200", "{}"})) {
            OAuth2Settings s = device();
            s.deviceAuthorizationUrl = stub.url;
            assertEquals("invalid_response", assertThrows(OAuth2Exception.class,
                    () -> DeviceLogin.run(s, OAuth2Registry.CLIENT, line -> { })).error());
        }
    }
}
