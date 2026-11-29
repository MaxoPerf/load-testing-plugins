import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.maxoperf.gatling.llm.LlmResult;
import com.maxoperf.gatling.llm.LlmTransport;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import scala.Option;

/** The client against the live mock server. */
class TransportIT {

  private static final ScheduledExecutorService SCHEDULER =
      Executors.newSingleThreadScheduledExecutor();

  @AfterAll
  static void shutdown() {
    SCHEDULER.shutdownNow();
  }

  @ParameterizedTest
  @CsvSource({
    "mock-ok,200,",
    "mock-no-usage,200,",
    "mock-no-tokens,200,",
    "mock-truncated,200,stream_truncated",
    "mock-error-event,200,provider_error",
    "mock-http-500,500,http_500",
    "mock-reasoning,200,",
    "mock-tool-call,200,",
    "mock-hang,200,timeout"
  })
  void scenarioMatrix(String model, int status, String errorCode) throws Exception {
    for (String provider : new String[] {"openai", "anthropic"}) {
      long limit = model.equals("mock-hang") ? 2 : 30;
      LlmResult result = call(provider, mock(provider), model, Duration.ofSeconds(limit));
      String where = provider + "/" + model + " " + result;
      assertEquals(status, result.status(), where);
      assertEquals(errorCode, result.errorCode().isDefined() ? result.errorCode().get() : null, where);
      if (errorCode != null) {
        assertTrue(result.ttftMs().isEmpty(), where);
        assertTrue(result.inputTokens().isEmpty() && result.outputTokens().isEmpty(), where);
        assertTrue(result.outputTokensPerSecond().isEmpty(), where);
      } else {
        boolean usage = !model.equals("mock-no-usage") && !model.equals("mock-no-tokens");
        assertEquals(usage, result.inputTokens().isDefined(), where);
        assertEquals(usage, result.outputTokens().isDefined(), where);
        assertEquals(usage, result.interTokenLatencyMs().isDefined(), where);
        assertEquals(!model.equals("mock-no-tokens"), result.ttftMs().isDefined(), where);
      }
      if (model.equals("mock-ok")) {
        assertEquals("", result.content(), "the transport keeps no response text: " + where);
        long ttft = (Long) (Object) result.ttftMs().get();
        assertTrue(ttft >= 150 && ttft <= 600, where);
        assertTrue(result.durationMs() >= 400, where);
        assertEquals("7", String.valueOf((Object) result.inputTokens().get()), where);
        assertEquals("5", String.valueOf((Object) result.outputTokens().get()), where);
      }
    }
  }

  @Test
  void totalTimeoutAbortsHang() throws Exception {
    long start = System.nanoTime();
    LlmResult result = call("openai", mock("openai"), "mock-hang", Duration.ofSeconds(2));
    assertEquals("timeout", result.errorCode().get());
    assertTrue(result.durationMs() >= 1900 && result.durationMs() < 3000, result.toString());
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3));
  }

  @Test
  void connectTimeout() throws Exception {
    LlmResult result = call("openai", "http://10.255.255.1/openai/v1", "mock-ok", Duration.ofSeconds(2));
    assertEquals("timeout", result.errorCode().get(), result.toString());
    assertEquals(0, result.status());
  }

  @Test
  void connectRefused() throws Exception {
    int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    LlmResult result = call("openai", "http://localhost:" + port, "mock-ok", Duration.ofSeconds(5));
    assertEquals("connect_error", result.errorCode().get(), result.toString());
  }

  @Test
  void headersPathsRedirectsAndStalledHeaders() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool(TransportIT::daemon));
    server.createContext(
        "/",
        exchange -> {
          var headers = exchange.getRequestHeaders();
          seen.add(
              exchange.getRequestURI().getPath()
                  + " " + headers.getFirst("Authorization")
                  + " " + headers.getFirst("x-api-key")
                  + " " + headers.getFirst("anthropic-version")
                  + " " + exchange.getProtocol());
          if (exchange.getRequestURI().getPath().startsWith("/stall")) {
            sleep(5_000);
          }
          exchange.getResponseHeaders().add("Location", "/elsewhere");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    // An error status whose body never ends: reported at once, then cut off by the deadline.
    server.createContext(
        "/slow-error",
        exchange -> {
          exchange.sendResponseHeaders(503, 0);
          OutputStream out = exchange.getResponseBody();
          out.write("busy".getBytes(StandardCharsets.UTF_8));
          out.flush();
          sleep(3_000);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      for (String provider : new String[] {"openai", "anthropic"}) {
        LlmResult result = call(provider, base + "/p/", "m", Duration.ofSeconds(5));
        assertEquals("http_302", result.errorCode().get(), result.toString());
      }
      assertEquals(
          List.of(
              "/p/chat/completions Bearer sk-test null null HTTP/1.1",
              "/p/v1/messages null sk-test 2023-06-01 HTTP/1.1"),
          seen);
      assertEquals(
          "timeout", call("openai", base + "/stall", "m", Duration.ofSeconds(1)).errorCode().get());

      LlmResult error = call("openai", base + "/slow-error", "m", Duration.ofSeconds(1));
      assertEquals("http_503", error.errorCode().get());
      assertTrue(error.durationMs() < 900, error.toString());
      sleep(1_500); // lets the deadline cancel the drain
    } finally {
      server.stop(0);
    }
  }

  @Test
  void completesExactlyOnce() throws Exception {
    var results = new LinkedBlockingQueue<LlmResult>();
    LlmTransport.send(
        request("openai", mock("openai"), "mock-ok", Duration.ofSeconds(1)),
        "openai",
        SCHEDULER,
        results::add);
    assertTrue(results.poll(5, TimeUnit.SECONDS).ok());
    assertNull(results.poll(1500, TimeUnit.MILLISECONDS), "a second completion");
  }

  @Test
  void badApiKeyNeverEchoed() {
    var left =
        LlmTransport.request(
            "openai",
            mock("openai"),
            Option.apply("sk-very-secret\r\nX-Injected: 1"),
            new byte[0],
            Duration.ofSeconds(1));
    assertFalse(left.toString().contains("secret"), left.toString());
    assertEquals("config_error: invalid_request_header", left.left().get());
  }

  private static Thread daemon(Runnable task) {
    Thread thread = new Thread(task);
    thread.setDaemon(true);
    return thread;
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  private static String mock(String provider) {
    String base = "http://localhost:" + System.getenv("TESTKIT_HTTP_PORT") + "/" + provider;
    return provider.equals("openai") ? base + "/v1" : base;
  }

  private static HttpRequest request(String provider, String baseUrl, String model, Duration timeout) {
    String body = "{\"model\":\"" + model + "\",\"stream\":true,\"messages\":[]}";
    return LlmTransport.request(
            provider,
            baseUrl,
            Option.apply("sk-test"),
            body.getBytes(StandardCharsets.UTF_8),
            timeout)
        .toOption()
        .get();
  }

  private static LlmResult call(String provider, String baseUrl, String model, Duration timeout)
      throws IOException, InterruptedException {
    var results = new LinkedBlockingQueue<LlmResult>();
    LlmTransport.send(request(provider, baseUrl, model, timeout), provider, SCHEDULER, results::add);
    LlmResult result = results.poll(timeout.toSeconds() + 5, TimeUnit.SECONDS);
    assertTrue(result != null, "no result for " + model);
    return result;
  }
}
