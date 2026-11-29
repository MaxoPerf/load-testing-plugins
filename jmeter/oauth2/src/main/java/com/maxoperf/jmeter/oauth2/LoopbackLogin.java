package com.maxoperf.jmeter.oauth2;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Interactive authorization code + PKCE: a human logs in, a loopback listener receives the code. */
final class LoopbackLogin {
    private LoopbackLogin() {
    }

    static Token run(OAuth2Settings s, TokenClient client, Consumer<String> printer) throws OAuth2Exception {
        String configured = s.redirectUri.isEmpty() ? OAuth2Settings.DEFAULT_REDIRECT : s.redirectUri;
        URI redirect;
        try {
            redirect = URI.create(configured);
        } catch (IllegalArgumentException e) {
            throw new OAuth2Exception(s.refName, 0, "invalid_redirect_uri");
        }
        if (!"http".equals(redirect.getScheme())
                || !("127.0.0.1".equals(redirect.getHost()) || "localhost".equals(redirect.getHost()))) {
            throw new OAuth2Exception(s.refName, 0, "invalid_redirect_uri");
        }
        String path = redirect.getPath().isEmpty() ? "/" : redirect.getPath();
        String state = Pkce.random();
        String verifier = Pkce.random();
        CompletableFuture<Map<String, String>> callback = new CompletableFuture<>();
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress(
                    InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), Math.max(redirect.getPort(), 0)), 0);
        } catch (IOException e) {
            throw new OAuth2Exception(s.refName, 0, "listen_failed", e);
        }
        server.createContext("/", exchange -> {
            Map<String, String> query = Pkce.query(exchange.getRequestURI().toString());
            boolean ours = path.equals(exchange.getRequestURI().getPath()) && state.equals(query.get("state"));
            byte[] page = (ours ? "Login received. You can close this window." : "Not found")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(ours ? 200 : 404, page.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(page);
            }
            exchange.close();
            if (ours) {
                callback.complete(query);
            }
        });
        server.start();
        boolean interrupted = false;
        try {
            String redirectUri = redirect.getPort() > 0 ? configured
                    : "http://" + redirect.getHost() + ":" + server.getAddress().getPort() + path;
            printer.accept("Open this URL to log in: " + Pkce.authorizationUrl(s, redirectUri, state, verifier));
            Map<String, String> query = callback.get(s.interactiveTimeoutSeconds, TimeUnit.SECONDS);
            return client.request(s, Pkce.codeGrant(s, query, redirectUri, verifier));
        } catch (TimeoutException e) {
            throw new OAuth2Exception(s.refName, "timeout", "login_timeout");
        } catch (InterruptedException e) {
            interrupted = true;
            throw new OAuth2Exception(s.refName, 0, "interrupted");
        } catch (ExecutionException e) {
            throw new IllegalStateException(e); // the future is only ever completed normally
        } finally {
            server.stop(0); // swallows the interrupt status, so restore it afterwards
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
