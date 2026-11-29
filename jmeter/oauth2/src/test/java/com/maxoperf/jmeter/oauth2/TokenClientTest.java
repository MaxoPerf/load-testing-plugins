package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TokenClientTest {
    private static final String OK = "{\"access_token\":\"at\",\"expires_in\":\"3600\",\"refresh_token\":\"rt\"}";
    private final TokenClient client = new TokenClient(5000);

    private static Map<String, String> grant(String type) {
        return Map.of("grant_type", type);
    }

    @Test
    void basicAuthFormEncodesBothPartsAndScopeAudienceExtrasAreSent() throws Exception {
        try (Support.Stub stub = new Support.Stub(r -> new String[] {"200", OK})) {
            OAuth2Settings s = Support.settings(stub.url);
            s.clientId = "a:b c";
            s.clientSecret = "d+e f";
            s.scope = "read write";
            s.audience = "api://x";
            s.extraParams = OAuth2Settings.parseParams("api", "resource=urn:r\n\n tenant = t1 ");
            Token token = client.request(s, grant("client_credentials"));

            Support.Request request = stub.requests.get(0);
            assertEquals("a%3Ab+c:d%2Be+f", new String(
                    Base64.getDecoder().decode(request.authorization.substring("Basic ".length())),
                    StandardCharsets.UTF_8));
            assertEquals(Map.of("grant_type", "client_credentials", "scope", "read write", "audience", "api://x",
                    "resource", "urn:r", "tenant", "t1"), Pkce.query(request.body));
            assertEquals("at", token.accessToken);
            assertEquals("rt", token.refreshToken);
            assertTrue(token.refreshAtMs == token.expiresAtMs - 60_000);
        }
    }

    @Test
    void postAndPublicClientsAndRenewalWithoutScope() throws Exception {
        try (Support.Stub stub = new Support.Stub(r -> new String[] {"200", "{\"access_token\":\"at\"}"})) {
            OAuth2Settings s = Support.settings(stub.url);
            s.clientAuth = "post";
            s.scope = "read";
            Token token = client.request(s, grant("refresh_token")); // a renewal of another grant
            s.clientSecret = "";
            s.clientAuth = "basic";
            s.grantType = "refresh_token";
            client.request(s, grant("refresh_token")); // the configured grant

            assertNull(stub.requests.get(0).authorization);
            assertEquals(Map.of("grant_type", "refresh_token", "client_id", "mock-client",
                    "client_secret", "mock-secret"), Pkce.query(stub.requests.get(0).body));
            assertNull(stub.requests.get(1).authorization);
            assertEquals(Map.of("grant_type", "refresh_token", "client_id", "mock-client", "scope", "read"),
                    Pkce.query(stub.requests.get(1).body));
            assertNull(token.refreshToken);
            assertEquals(Long.MAX_VALUE, token.refreshAtMs);
        }
    }

    /** RFC 7636 appendix B */
    @Test
    void pkceChallengeAndAuthorizationUrl() throws Exception {
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge(verifier));
        assertEquals(43, Pkce.random().length());
        OAuth2Settings s = Support.settings("http://x/token");
        s.authorizationUrl = "http://idp/authorize?tenant=1";
        s.scope = "a b";
        s.audience = "aud";
        s.extraParams = OAuth2Settings.parseParams("api", "prompt=login\nstate=forged");
        String url = Pkce.authorizationUrl(s, "http://127.0.0.1:1/callback", "st", verifier);
        assertTrue(url.startsWith("http://idp/authorize?tenant=1&response_type=code&"), url);
        Map<String, String> query = Pkce.query(url + "#fragment");
        assertEquals("S256", query.get("code_challenge_method"));
        assertEquals(Pkce.challenge(verifier), query.get("code_challenge"));
        assertEquals("a b", query.get("scope"));
        assertEquals("aud", query.get("audience"));
        assertEquals("login", query.get("prompt"));
        assertEquals("st", query.get("state"));
        assertEquals(Map.of("ok", "1"), Pkce.query("x?bad=%zz&=2&novalue&ok=1"));
        assertThrows(OAuth2Exception.class, () -> OAuth2Settings.parseParams("api", "noequals"));
    }

    private String failure(OAuth2Settings s) {
        return assertThrows(OAuth2Exception.class, () -> client.request(s, grant("client_credentials")))
                .getMessage();
    }

    @Test
    void errorsHoldStatusAndSanitisedErrorOnly() throws Exception {
        String sentinel = "SENTINEL";
        String[][] cases = {
            {"400", "{\"error\":\"invalid_scope\",\"error_description\":\"SENTINEL\"}", "400 error=invalid_scope"},
            {"400", "{\"error\":\"bad secret=SENTINEL\\n\"}", "400 error=unrecognized"},
            {"400", "{\"error\":\"" + "e".repeat(65) + "\"}", "400 error=unrecognized"},
            {"500", "<html>SENTINEL</html>", "500 error="},
            {"302", "", "302 error="},
            {"200", "not json SENTINEL", "200 error=invalid_response"},
            {"200", "[\"SENTINEL\"]", "200 error=invalid_response"},
            {"200", "{\"token_type\":\"SENTINEL\"}", "200 error=invalid_response"},
        };
        for (String[] c : cases) {
            try (Support.Stub stub = new Support.Stub(r -> new String[] {c[0], c[1]})) {
                OAuth2Exception e = assertThrows(OAuth2Exception.class,
                        () -> client.request(Support.settings(stub.url), grant("client_credentials")));
                assertEquals("OAuth2 token error [api]: status=" + c[2], e.getMessage());
                for (Throwable t = e; t != null; t = t.getCause()) {
                    assertFalse(String.valueOf(t.getMessage()).contains(sentinel), t.toString());
                }
                assertEquals(1, stub.requests.size());
            }
        }
    }

    /** The read timeout restarts on every byte: only a total deadline ends a dripping response. */
    @Test
    void aDrippingResponseHitsTheTotalDeadline() throws Exception {
        for (boolean chunked : new boolean[] {true, false}) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, chunked ? 0 : 1000);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 60; i++) {
                        out.write(' ');
                        out.flush();
                        Thread.sleep(100);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            try {
                long start = System.currentTimeMillis();
                OAuth2Exception e = assertThrows(OAuth2Exception.class, () -> new TokenClient(700).request(
                        Support.settings("http://127.0.0.1:" + server.getAddress().getPort() + "/token"),
                        grant("client_credentials")));
                assertTrue(System.currentTimeMillis() - start < 3000);
                assertEquals("OAuth2 token error [api]: status=timeout error=", e.getMessage());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void onlyNetworkFailuresAreRetryable() throws Exception {
        assertTrue(attempt("http://127.0.0.1:1/token").retryable(), "refused");
        assertFalse(attempt("not a url").retryable(), "bad URL");
        assertFalse(attempt("ftp://127.0.0.1/token").retryable(), "unsupported scheme");
        assertFalse(attempt("http:///token").retryable(), "no host");
        try (ServerSocket plain = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread server = new Thread(() -> { // answers a TLS hello in clear text
                try (Socket socket = plain.accept()) {
                    socket.getOutputStream().write("HTTP/1.1 400 no\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    socket.shutdownOutput();
                    socket.getInputStream().readAllBytes(); // closing with unread input would reset
                } catch (IOException e) {
                    // the client hung up
                }
            });
            server.start();
            assertFalse(attempt("https://127.0.0.1:" + plain.getLocalPort() + "/token").retryable(), "TLS");
        }
    }

    private OAuth2Exception attempt(String url) {
        return assertThrows(OAuth2Exception.class,
                () -> client.request(Support.settings(url), grant("client_credentials")));
    }

    @Test
    void connectErrorsAndTimeouts() throws Exception {
        String refused = "OAuth2 token error [api]: status=connect_error error=";
        assertEquals(refused, failure(Support.settings("http://127.0.0.1:1/token")));
        assertEquals(refused, failure(Support.settings("not a url")));

        OAuth2Exception connect = assertThrows(OAuth2Exception.class, () -> new TokenClient(1000)
                .request(Support.settings("http://10.255.255.1/token"), grant("client_credentials")));
        assertEquals("OAuth2 token error [api]: status=timeout error=", connect.getMessage());

        try (Support.Stub slow = new Support.Stub(r -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new String[] {"200", OK};
        })) {
            OAuth2Exception read = assertThrows(OAuth2Exception.class, () -> new TokenClient(300)
                    .request(Support.settings(slow.url), grant("client_credentials")));
            assertEquals("OAuth2 token error [api]: status=timeout error=", read.getMessage());
        }
    }
}
