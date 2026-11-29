package com.maxoperf.jmeter.oauth2;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.util.JMeterUtils;

/** Test helpers: in-process JMeter, a stub identity server, and the "human" of the browser flows. */
final class Support {
    static final String TESTKIT = "http://localhost:" + System.getenv("TESTKIT_HTTP_PORT");
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static {
        try {
            Path properties = Files.createTempFile("jmeter", ".properties");
            JMeterUtils.loadJMeterProperties(properties.toString());
            JMeterUtils.setLocale(Locale.ENGLISH);
            Files.delete(properties);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Support() {
    }

    static JMeterVariables newVariables() {
        JMeterVariables variables = new JMeterVariables();
        JMeterContextService.getContext().setVariables(variables);
        return variables;
    }

    static OAuth2Settings settings(String tokenUrl) {
        OAuth2Settings s = new OAuth2Settings();
        s.refName = "api";
        s.tokenUrl = tokenUrl;
        s.clientId = "mock-client";
        s.clientSecret = "mock-secret";
        return s;
    }

    static final class Request {
        String path;
        String authorization;
        String body;
    }

    /** Answers {@code [status, body]} per request. */
    static final class Stub implements AutoCloseable {
        final List<Request> requests = new CopyOnWriteArrayList<>();
        private final HttpServer server;
        final String url;

        Stub(Function<Request, String[]> answer) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                Request request = new Request();
                request.path = exchange.getRequestURI().getPath();
                request.authorization = exchange.getRequestHeaders().getFirst("Authorization");
                request.body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(request);
                String[] reply = answer.apply(request);
                byte[] body = reply[1].getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(Integer.parseInt(reply[0]), body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    static HttpResponse<String> get(String url, String... headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return send(request.build());
    }

    static HttpResponse<String> post(String url, String form) {
        return send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build());
    }

    private static HttpResponse<String> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static String first(String regex, String text) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        if (!matcher.find()) {
            throw new AssertionError(regex + " not found in " + text);
        }
        return matcher.group(1);
    }

    /** Opens the authorization URL and logs in; returns the redirect the identity server sends. */
    static String login(String authorizationUrl, String user, String password) {
        HttpResponse<String> page = get(authorizationUrl);
        String requestId = first("name=\"request_id\" value=\"([^\"]+)\"", page.body());
        HttpResponse<String> redirect = post(URI.create(authorizationUrl).resolve("/oauth/login").toString(),
                "request_id=" + requestId + "&username=" + user + "&password=" + password);
        return redirect.headers().firstValue("Location")
                .orElseThrow(() -> new AssertionError("no redirect: " + redirect.body()));
    }

    /** The {@code sub} the protected resource sees for a token. */
    static String subject(String token) {
        HttpResponse<String> response = get(TESTKIT + "/oauth/protected", "Authorization", "Bearer " + token);
        if (response.statusCode() != 200) {
            throw new AssertionError("protected: " + response.statusCode());
        }
        return first("\"sub\": ?\"([^\"]*)\"", response.body());
    }

    static void resetStats() {
        post(TESTKIT + "/oauth/stats/reset", "");
    }

    static int tokenRequests(String grant) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(grant) + "\": ?(\\d+)")
                .matcher(get(TESTKIT + "/oauth/stats").body());
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }
}
