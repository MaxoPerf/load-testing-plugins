package com.maxoperf.gatling;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Optional {@code GET}/{@code PATCH /state} endpoint. It only reads and rewrites {@code
 * runtime.json}; the simulation applies a change the same way it applies any other write.
 *
 * <p>Every thread it creates is a daemon: it never keeps the JVM alive. Nothing here may reference
 * {@link MaxoPerf} methods, because it is started from that class's static initializer.
 */
final class ControlHttpServer {

  static final String PORT_ENV = "MAXOPERF_LIVE_CONTROLS_HTTP_PORT";
  static final String HOST_ENV = "MAXOPERF_LIVE_CONTROLS_HTTP_HOST";
  static final String TOKEN_ENV = "MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN";
  static final String MARKER_FILENAME = "externally-managed";
  static final int MAX_BODY_BYTES = 64 * 1024;

  /** Time for one request and its response; a slower client is disconnected. */
  static final int EXCHANGE_LIMIT_SECONDS = 5;

  /** Created on demand; enough that a few slow clients do not queue the others behind them. */
  private static final int WORKERS = 32;

  private static final Pattern LOOPBACK_HOST_HEADER =
      Pattern.compile("(localhost|127\\.0\\.0\\.1|\\[::1\\])(:\\d{1,5})?", Pattern.CASE_INSENSITIVE);

  private final byte[] authorization;
  private final Path directory;

  private ControlHttpServer(String token, Path directory) {
    this.authorization =
        token == null ? null : ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    this.directory = directory;
  }

  /** Start the endpoint if the environment asks for it. Returns {@code null} when it did not. */
  static HttpServer startIfConfigured() {
    return startIfConfigured(System::getenv);
  }

  static HttpServer startIfConfigured(Function<String, String> env) {
    String rawPort = trimToNull(env.apply(PORT_ENV));
    if (rawPort == null) {
      return null;
    }
    int port;
    try {
      port = Integer.parseInt(rawPort);
    } catch (NumberFormatException e) {
      port = -1;
    }
    if (port < 1 || port > 65535) {
      return notStarted(PORT_ENV + " must be a port number from 1 to 65535, got: " + rawPort);
    }
    Path directory = Paths.get(RuntimeStateSource.resolveDirectory());
    if (Files.exists(directory.resolve(MARKER_FILENAME))) {
      return notStarted("runtime directory is externally managed");
    }
    String host = trimToNull(env.apply(HOST_ENV));
    return start(
        host == null ? "127.0.0.1" : host, port, trimToNull(env.apply(TOKEN_ENV)), directory);
  }

  static HttpServer start(String host, int port, String token, Path directory) {
    InetAddress address;
    try {
      address = InetAddress.getByName(host);
    } catch (IOException e) {
      return notStarted("cannot resolve " + HOST_ENV + " " + host);
    }
    if (token == null && !address.isLoopbackAddress()) {
      return notStarted(host + " is not a loopback address; set " + TOKEN_ENV);
    }
    try {
      Files.createDirectories(directory);
    } catch (IOException e) {
      return notStarted(unusable(directory));
    }
    if (!Files.isWritable(directory)) {
      return notStarted(unusable(directory));
    }

    ControlHttpServer handler = new ControlHttpServer(token, directory);
    InetSocketAddress bind = new InetSocketAddress(address, port);
    AtomicReference<HttpServer> started = new AtomicReference<HttpServer>();
    AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    // HttpServer's dispatcher thread inherits the daemon flag of the thread calling start().
    Thread starter =
        daemon(
            () -> {
              try {
                HttpServer server = HttpServer.create(bind, 0);
                server.createContext("/", handler::handle);
                server.setExecutor(boundedExecutor());
                server.start();
                started.set(server);
              } catch (Throwable e) {
                failure.set(e);
              }
            },
            "maxoperf-control-starter");
    starter.start();
    try {
      starter.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (failure.get() != null) {
      return notStarted("cannot listen on " + host + ":" + port + " (" + failure.get() + ")");
    }
    HttpServer server = started.get();
    if (server != null) {
      log(
          "control endpoint listening on "
              + host
              + ":"
              + server.getAddress().getPort()
              + (token == null ? "" : " (bearer token required)"));
    }
    return server;
  }

  /**
   * The JDK server has no read timeout of its own (only a JVM-wide property), so a half-sent request
   * would hold its thread for ever, before authentication. Interrupting the thread closes its
   * connection.
   */
  private static Executor boundedExecutor() {
    ThreadPoolExecutor workers =
        new ThreadPoolExecutor(
            WORKERS,
            WORKERS,
            30,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            task -> daemon(task, "maxoperf-control-http"));
    workers.allowCoreThreadTimeOut(true);
    ScheduledThreadPoolExecutor watchdog =
        new ScheduledThreadPoolExecutor(1, task -> daemon(task, "maxoperf-control-watchdog"));
    watchdog.setRemoveOnCancelPolicy(true);
    return exchange -> workers.execute(() -> runBounded(exchange, watchdog));
  }

  private static void runBounded(Runnable exchange, ScheduledExecutorService watchdog) {
    Thread worker = Thread.currentThread();
    AtomicBoolean done = new AtomicBoolean();
    ScheduledFuture<?> limit =
        watchdog.schedule(
            () -> {
              synchronized (done) {
                if (!done.get()) {
                  worker.interrupt();
                }
              }
            },
            EXCHANGE_LIMIT_SECONDS,
            TimeUnit.SECONDS);
    try {
      exchange.run();
    } finally {
      synchronized (done) {
        done.set(true);
        Thread.interrupted(); // never carried over to the next request
      }
      limit.cancel(false);
    }
  }

  private void handle(HttpExchange exchange) throws IOException {
    try {
      route(exchange);
    } catch (RuntimeException e) {
      log("request failed: " + e.getClass().getName()); // no message: it may quote the request
      if (exchange.getResponseCode() == -1) {
        error(exchange, 500, "internal_error", null);
      }
    } finally {
      exchange.close();
    }
  }

  private void route(HttpExchange exchange) throws IOException {
    if (authorization != null) {
      String header = exchange.getRequestHeaders().getFirst("Authorization");
      if (header == null
          || !MessageDigest.isEqual(
              authorization, header.getBytes(StandardCharsets.ISO_8859_1))) {
        exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
        error(exchange, 401, "unauthorized", null);
        return;
      }
    } else if (!loopbackHost(exchange.getRequestHeaders().get("Host"))) {
      error(exchange, 403, "forbidden_host", null);
      return;
    }
    if (!"/state".equals(exchange.getRequestURI().getPath())) {
      error(exchange, 404, "not_found", null);
      return;
    }
    String method = exchange.getRequestMethod();
    if ("GET".equals(method)) {
      send(exchange, 200, StateDocument.read(directory).toJson());
    } else if ("PATCH".equals(method)) {
      patch(exchange);
    } else {
      exchange.getResponseHeaders().set("Allow", "GET, PATCH");
      error(exchange, 405, "method_not_allowed", null);
    }
  }

  private void patch(HttpExchange exchange) throws IOException {
    String type = exchange.getRequestHeaders().getFirst("Content-Type");
    if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
      error(exchange, 415, "unsupported_media_type", null);
      return;
    }
    InputStream in = exchange.getRequestBody();
    byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
    if (body.length > MAX_BODY_BYTES) {
      error(exchange, 413, "payload_too_large", null);
      return;
    }
    String updated;
    // One writer at a time, so two PATCHes cannot both start from the same revision.
    synchronized (this) {
      StateDocument document = StateDocument.read(directory);
      try {
        document.merge(Json.parse(new String(body, StandardCharsets.UTF_8)));
      } catch (RuntimeException e) {
        error(exchange, 400, "invalid_body", e.getMessage());
        return;
      }
      try {
        document.writeAtomically(directory);
      } catch (IOException e) {
        log("could not write the state file: " + e);
        error(exchange, 500, "write_failed", null);
        return;
      }
      updated = document.toJson();
    }
    send(exchange, 200, updated);
  }

  private static boolean loopbackHost(List<String> host) {
    return host != null && host.size() == 1 && LOOPBACK_HOST_HEADER.matcher(host.get(0)).matches();
  }

  private static void error(HttpExchange exchange, int status, String code, String detail)
      throws IOException {
    Map<String, Object> body = new LinkedHashMap<String, Object>();
    body.put("error", code);
    if (detail != null) {
      body.put("detail", detail);
    }
    StringBuilder json = new StringBuilder();
    StateDocument.write(json, body);
    send(exchange, status, json.toString());
  }

  private static void send(HttpExchange exchange, int status, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    boolean head = "HEAD".equals(exchange.getRequestMethod());
    exchange.sendResponseHeaders(status, head ? -1 : bytes.length);
    if (!head) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    }
  }

  private static String unusable(Path directory) {
    return "cannot write to " + directory + "; set " + RuntimeStateSource.DIR_ENV_VAR;
  }

  private static HttpServer notStarted(String reason) {
    log("control endpoint not started: " + reason);
    return null;
  }

  static void log(String message) {
    System.err.println("[maxoperf] " + message);
  }

  private static Thread daemon(Runnable task, String name) {
    Thread thread = new Thread(task, name);
    thread.setDaemon(true);
    return thread;
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
