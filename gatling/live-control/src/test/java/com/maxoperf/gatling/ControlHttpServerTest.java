package com.maxoperf.gatling;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ControlHttpServerTest {

  @TempDir Path dir;

  private final List<HttpServer> servers = new ArrayList<HttpServer>();
  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private PrintStream originalErr;

  @BeforeEach
  void captureStderr() {
    originalErr = System.err;
    System.setErr(new PrintStream(stderr, true));
    RuntimeState.HIGH_WATER.set(0);
  }

  @AfterEach
  void stop() {
    System.setErr(originalErr);
    System.clearProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY);
    servers.forEach(server -> server.stop(0));
    MaxoPerf.resetForTesting();
  }

  @Test
  void getWithoutFile() throws Exception {
    Http.Response response = Http.get(start(null));

    assertEquals(200, response.status);
    assertEquals(
        "{\"revision\":0,\"updatedAtUnixMs\":null,\"properties\":{},\"virtualUsers\":null,"
            + "\"throughputRps\":null,\"paused\":false,\"files\":[]}",
        response.body);
    assertTrue(response.headers.toLowerCase().contains("content-type: application/json"));
    assertFalse(Files.exists(state()));
  }

  @Test
  void patchMergesAndBumps() throws Exception {
    int port = start(null);
    long[] clock = {1_000L};
    MaxoPerf.useForTesting(
        new RuntimeStateSource(dir, () -> clock[0], RuntimeStateSource.DEFAULT_POLL_MS),
        StartupProfile.of(25, 0d));
    assertEquals(25, MaxoPerf.vus());

    Http.Response first = Http.patch(port, "{\"virtualUsers\":50.0,\"properties\":{\"a\":\"1\"}}");
    assertEquals(200, first.status);
    assertTrue(first.body.startsWith("{\"revision\":1,\"updatedAtUnixMs\":"), first.body);
    assertTrue(first.body.contains("\"virtualUsers\":50,"), first.body);
    assertEquals(first.body, Files.readString(state()));

    Http.Response second =
        Http.send(
            port,
            "PATCH",
            "/state",
            "{\"throughputRps\":2.5,\"paused\":true,\"properties\":{\"b\":\"q\\\"\\\\\\n\\ud800\"}}",
            "Host: localhost",
            "Content-Type: Application/JSON; charset=utf-8");
    assertEquals(200, second.status);
    assertTrue(second.body.startsWith("{\"revision\":2,"), second.body);
    Map<?, ?> doc = (Map<?, ?>) Json.parse(second.body);
    assertEquals(50d, doc.get("virtualUsers"));
    assertEquals(2.5d, doc.get("throughputRps"));
    assertEquals(Boolean.TRUE, doc.get("paused"));
    assertEquals(Map.of("a", "1", "b", "q\"\\\n\ud800"), doc.get("properties"));
    assertEquals(second.body, Http.get(port).body);

    clock[0] += RuntimeStateSource.DEFAULT_POLL_MS + 1;
    assertEquals(50, MaxoPerf.vus());
    assertEquals(2.5d, MaxoPerf.throughputRps());
    assertTrue(MaxoPerf.paused());
    assertEquals(2L, MaxoPerf.revision());

    Http.Response cleared = Http.patch(port, "{\"virtualUsers\":null,\"throughputRps\":null}");
    assertTrue(cleared.body.contains("\"virtualUsers\":null,\"throughputRps\":null"), cleared.body);
    assertTrue(Http.patch(port, "{}").body.startsWith("{\"revision\":4,"));
    try (var files = Files.list(dir)) {
      assertEquals(1, files.count(), "no temp file left behind");
    }
  }

  @Test
  void nullDeletesProperty() throws Exception {
    int port = start(null);
    Http.patch(port, "{\"properties\":{\"a\":\"1\",\"b\":\"2\"}}");

    Http.Response response = Http.patch(port, "{\"properties\":{\"a\":null,\"zz\":null}}");

    assertEquals(Map.of("b", "2"), ((Map<?, ?>) Json.parse(response.body)).get("properties"));
  }

  @Test
  void preservesFilesAndUnknownKeys() throws Exception {
    write(
        "{\"revision\":4,\"updatedAtUnixMs\":1,\"properties\":{},\"virtualUsers\":null,"
            + "\"throughputRps\":1e999,\"paused\":false,\"files\":[\"data.csv\"],"
            + "\"extra\":{\"n\":3,\"f\":1.5,\"big\":1e20,\"list\":[true,null,\"x\"]}}");

    Http.Response response = Http.patch(start(null), "{\"paused\":true}");

    assertEquals(200, response.status);
    assertTrue(response.body.contains("\"throughputRps\":null"), response.body);
    assertTrue(
        response.body.endsWith(
            "\"files\":[\"data.csv\"],\"extra\":{\"n\":3,\"f\":1.5,\"big\":1.0E20,"
                + "\"list\":[true,null,\"x\"]}}"),
        response.body);
    assertTrue(response.body.startsWith("{\"revision\":5,"));
  }

  @Test
  void patchOverMissingOrGarbageUsesHighWater() throws Exception {
    int port = start(null);
    assertTrue(Http.patch(port, "{}").body.startsWith("{\"revision\":1,"));

    RuntimeState.HIGH_WATER.set(0);
    write("{\"revision\":7}");
    new RuntimeStateSource(dir, () -> 0L, 250L).refreshNow(); // a read by the helper counts
    Files.delete(state());
    assertTrue(Http.patch(port, "{}").body.startsWith("{\"revision\":8,"));

    write("not json");
    Http.Response response = Http.patch(port, "{\"virtualUsers\":3}");
    assertTrue(response.body.startsWith("{\"revision\":9,"), response.body);

    write("[1]");
    assertTrue(Http.get(port).body.startsWith("{\"revision\":0,"));
  }

  @Test
  void validFileBelowHighWaterContinuesFromHighWater() throws Exception {
    int port = start(null);
    write("{\"revision\":20}");
    Http.get(port);
    write("{\"revision\":2}");

    assertTrue(Http.patch(port, "{}").body.startsWith("{\"revision\":21,"));
  }

  @Test
  void propertyLimitAfterMerge() throws Exception {
    int port = start(null);
    assertEquals(200, Http.patch(port, properties(0, 60)).status);

    Http.Response tooMany = Http.patch(port, properties(60, 41));
    assertEquals(400, tooMany.status);
    assertTrue(tooMany.body.startsWith("{\"error\":\"invalid_body\""), tooMany.body);

    assertEquals(200, Http.patch(port, properties(60, 40)).status);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"virtualUser\":1}",
        "{\"revision\":9}",
        "{\"virtualUsers\":-1}",
        "{\"virtualUsers\":1000001}",
        "{\"virtualUsers\":1.5}",
        "{\"virtualUsers\":1e999}",
        "{\"virtualUsers\":\"5\"}",
        "{\"throughputRps\":-0.1}",
        "{\"throughputRps\":1e999}",
        "{\"throughputRps\":\"1\"}",
        "{\"paused\":\"true\"}",
        "{\"paused\":null}",
        "{\"properties\":null}",
        "{\"properties\":[]}",
        "{\"properties\":{\"a\":1}}",
        "{\"virtualUsers\":1,\"paused\":0}",
        "{\"properties\":{\"a\":\"\\uZZZZ\"}}",
        "[]",
        "",
        "{"
      })
  void rejectsEachBadInput(String body) throws Exception {
    write("{\"revision\":3,\"properties\":{}}");
    byte[] before = Files.readAllBytes(state());

    Http.Response response = Http.patch(start(null), body);

    assertEquals(400, response.status, body);
    assertTrue(response.body.startsWith("{\"error\":\"invalid_body\",\"detail\":"), response.body);
    assertArrayEquals(before, Files.readAllBytes(state()));
  }

  @Test
  void status404_405_413_415() throws Exception {
    int port = start(null);
    String host = "Host: localhost";
    String json = "Content-Type: application/json";

    assertEquals(404, Http.send(port, "GET", "/", null, host).status);
    assertEquals(404, Http.send(port, "GET", "/state/x", null, host).status);
    assertEquals(404, Http.send(port, "POST", "/other", "{}", host).status);
    assertEquals(405, Http.send(port, "POST", "/state", "{}", host, json).status);
    assertEquals(405, Http.send(port, "HEAD", "/state", null, host).status);
    assertEquals(405, Http.send(port, "OPTIONS", "/state", null, host).status);
    assertEquals(415, Http.send(port, "PATCH", "/state", "{}", host).status);
    assertEquals(415, Http.send(port, "PATCH", "/state", "{}", host, "Content-Type: text/plain").status);

    String padding = " ".repeat(ControlHttpServer.MAX_BODY_BYTES - 2);
    assertEquals(200, Http.patch(port, "{}" + padding).status);
    Http.Response tooLarge = Http.patch(port, "{} " + padding);
    assertEquals(413, tooLarge.status);
    assertEquals("{\"error\":\"payload_too_large\"}", tooLarge.body);
  }

  @Test
  void writeFailureIs500() throws Exception {
    int port = start(null);
    Files.createDirectories(state().resolve("not-empty"));

    Http.Response response = Http.patch(port, "{}");

    assertEquals(500, response.status);
    assertEquals("{\"error\":\"write_failed\"}", response.body);
    try (var files = Files.list(dir)) {
      assertEquals(1, files.count(), "temp file removed");
    }
  }

  @Test
  void slowRequestsDoNotBlockTheEndpoint() throws Exception {
    int port = start(null);
    List<Socket> slow = new ArrayList<Socket>();
    try {
      for (int i = 0; i < 10; i++) {
        slow.add(halfSent(port, "GET /state HTTP/1.1\r\nHost: loc"));
        slow.add(
            halfSent(
                port,
                "PATCH /state HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: 100\r\n\r\n{\"pa"));
      }
      Thread.sleep(200);

      assertEquals(200, Http.get(port).status); // fails after the client's 10 s read timeout
      for (Socket socket : slow) {
        socket.setSoTimeout(30_000);
        assertClosedByServer(socket);
      }
      assertFalse(Files.exists(state()), "a cut-off PATCH writes nothing");
      assertEquals(200, Http.get(port).status);
    } finally {
      for (Socket socket : slow) {
        socket.close();
      }
    }
  }

  @Test
  void getReturnsANormalizedDocument() throws Exception {
    int port = start(null);
    write(
        "{\"revision\":-3,\"updatedAtUnixMs\":\"x\",\"properties\":[1],\"virtualUsers\":-5,"
            + "\"throughputRps\":-1,\"paused\":\"true\",\"files\":\"a\",\"extra\":1}");
    String defaults =
        "{\"revision\":0,\"updatedAtUnixMs\":null,\"properties\":{},\"virtualUsers\":null,"
            + "\"throughputRps\":null,\"paused\":false,\"files\":[]";
    assertEquals(defaults + ",\"extra\":1}", Http.get(port).body);

    for (String bad : new String[] {"1.5", "1000001", "\"5\"", "true", "1e999"}) {
      write("{\"revision\":" + bad + ",\"virtualUsers\":" + bad + "}");
      Map<?, ?> doc = (Map<?, ?>) Json.parse(Http.get(port).body);
      assertNull(doc.get("virtualUsers"), bad);
      if (!bad.equals("1000001")) {
        assertEquals(0d, doc.get("revision"), bad);
      }
    }
    write("{\"updatedAtUnixMs\":-1,\"virtualUsers\":7.0,\"throughputRps\":2.5,\"paused\":true}");
    assertEquals(
        "{\"revision\":0,\"updatedAtUnixMs\":null,\"properties\":{},\"virtualUsers\":7,"
            + "\"throughputRps\":2.5,\"paused\":true,\"files\":[]}",
        Http.get(port).body);
  }

  @Test
  void responsesKeepOnlyStringProperties() throws Exception {
    int port = start(null);
    write("{\"revision\":1,\"properties\":{\"a\":\"1\",\"n\":5,\"b\":true,\"o\":{},\"l\":[],\"z\":null}}");
    Map<String, String> strings = Map.of("a", "1");

    assertEquals(strings, ((Map<?, ?>) Json.parse(Http.get(port).body)).get("properties"));
    assertEquals(strings, ((Map<?, ?>) Json.parse(Http.patch(port, "{}").body)).get("properties"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"virtualUsers\":+5}",
        "{\"virtualUsers\":05}",
        "{\"virtualUsers\":5.}",
        "{\"throughputRps\":.5}",
        "{\"throughputRps\":-01}",
        "{\"properties\":{\"a\":\"\\u+12a\"}}",
        "{\"properties\":{\"a\":\"b\tc\"}}"
      })
  void rejectsWhatIsNotJson(String body) throws Exception {
    assertEquals(400, Http.patch(start(null), body).status, body);
  }

  @Test
  void challengeAndAllowHeaders() throws Exception {
    int port = start("t");
    Http.Response unauthorized = Http.get(port);
    assertTrue(
        unauthorized.headers.toLowerCase().contains("www-authenticate: bearer"), unauthorized.headers);

    Http.Response method =
        Http.send(port, "POST", "/state", "{}", "Host: localhost", "Authorization: Bearer t");
    assertEquals(405, method.status);
    assertTrue(method.headers.contains("Allow: GET, PATCH"), method.headers);
  }

  @Test
  void configuredTokenIsTrimmed() throws Exception {
    System.setProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY, dir.toString());
    int port = freePort();
    keep(ControlHttpServer.startIfConfigured(env("" + port, null, " t0ken\n")));
    assertEquals(200, auth(port, "Bearer t0ken").status);

    int open = freePort();
    keep(ControlHttpServer.startIfConfigured(env("" + open, null, "  ")));
    assertEquals(200, Http.get(open).status);
  }

  @Test
  void unexpectedFailureIsInternalError() throws Exception {
    URI uri = URI.create("jar:" + dir.resolve("state.zip").toUri());
    FileSystem zip = FileSystems.newFileSystem(uri, Map.of("create", "true"));
    int port;
    try {
      port = start(null, zip.getPath("/runtime"));
    } finally {
      zip.close(); // every later file operation throws an unchecked exception
    }

    Http.Response response = Http.patch(port, "{}");

    assertEquals(500, response.status);
    assertEquals("{\"error\":\"internal_error\"}", response.body);
  }

  @Test
  void tokenRequiredWhenSet() throws Exception {
    int port = start("s3cret-token");

    assertEquals(401, Http.get(port).status);
    assertEquals("{\"error\":\"unauthorized\"}", Http.get(port).body);
    assertEquals(401, auth(port, "Bearer wrong").status);
    assertEquals(401, auth(port, "s3cret-token").status);
    // Authentication comes before routing, and a valid token makes the Host header irrelevant.
    assertEquals(401, Http.send(port, "GET", "/other", null, "Host: evil.test").status);
    assertEquals(200, auth(port, "Bearer s3cret-token").status);
  }

  @Test
  void hostGuardWithoutToken() throws Exception {
    int port = start(null);

    for (String bad : new String[] {"evil.test", "localhost.evil.test", "127.0.0.2", "::1"}) {
      Http.Response response = Http.send(port, "GET", "/state", null, "Host: " + bad);
      assertEquals(403, response.status, bad);
      assertEquals("{\"error\":\"forbidden_host\"}", response.body);
    }
    assertEquals(403, Http.send(port, "GET", "/state", null).status);
    assertEquals(403, Http.send(port, "GET", "/state", null, "Host: localhost", "Host: a").status);
    for (String good : new String[] {"localhost", "localhost:1", "127.0.0.1:6565", "[::1]", "[::1]:80"}) {
      Http.Response response =
          Http.send(port, "GET", "/state", null, "Host: " + good, "Origin: http://evil.test");
      assertEquals(200, response.status, good);
      assertFalse(response.headers.toLowerCase().contains("access-control-"), response.headers);
    }
  }

  @Test
  void nonLoopbackNeedsToken() {
    assertNull(ControlHttpServer.start("0.0.0.0", 0, null, dir));
    assertOneLine("set MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN");

    stderr.reset();
    assertNotNull(keep(ControlHttpServer.start("0.0.0.0", 0, "t", dir)));
    assertOneLine("bearer token required");

    stderr.reset();
    assertNull(ControlHttpServer.start("no-such-host.invalid", 0, "t", dir));
    assertOneLine("cannot resolve");
  }

  @Test
  void portBusy() throws Exception {
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      assertNull(ControlHttpServer.start("127.0.0.1", taken.getLocalPort(), null, dir));
    }
    assertOneLine("cannot listen on");
  }

  @ParameterizedTest
  @ValueSource(strings = {"abc", "0", "-1", "65536"})
  void badPort(String port) {
    assertNull(ControlHttpServer.startIfConfigured(env(port, null, null)));
    assertOneLine("must be a port number");
  }

  @Test
  void unsetPortIsSilent() {
    assertNull(ControlHttpServer.startIfConfigured(env(null, null, null)));
    assertNull(ControlHttpServer.startIfConfigured(env("  ", null, null)));
    assertNull(ControlHttpServer.startIfConfigured());
    assertEquals("", stderr.toString());
  }

  @Test
  void unwritableDir() throws Exception {
    Path file = Files.writeString(dir.resolve("a-file"), "x");

    assertNull(ControlHttpServer.start("127.0.0.1", 0, null, file.resolve("runtime")));

    assertOneLine("set MAXOPERF_RUNTIME_DIR");
  }

  @Test
  void externallyManagedMarkerDisablesEndpoint() throws Exception {
    System.setProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY, dir.toString());
    int port = freePort();
    Path marker = Files.createFile(dir.resolve("externally-managed"));

    assertNull(ControlHttpServer.startIfConfigured(env("" + port, null, null)));
    assertThrows(ConnectException.class, () -> Http.get(port));
    assertOneLine("[maxoperf] control endpoint not started: runtime directory is externally managed");

    Files.delete(marker);
    assertNotNull(keep(ControlHttpServer.startIfConfigured(env("" + port, null, null))));
    assertEquals(200, Http.get(port).status);
  }

  @Test
  void tokenNeverLogged() throws Exception {
    System.setProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY, dir.toString());
    String token = "very-secret-token-value";
    int port = freePort();
    HttpServer server =
        keep(ControlHttpServer.startIfConfigured(env("" + port, "127.0.0.1", token)));
    assertNotNull(server);
    String bearer = "Authorization: Bearer " + token;
    Http.send(port, "PATCH", "/state", "{bad", bearer, "Content-Type: application/json");
    Http.send(port, "GET", "/state", null, bearer + "-wrong");
    Files.createDirectories(state().resolve("not-empty"));
    Http.Response failed =
        Http.send(port, "PATCH", "/state", "{}", bearer, "Content-Type: application/json");
    // Second start on the same port: the failure line must not carry the token either.
    assertNull(ControlHttpServer.startIfConfigured(env("" + port, "127.0.0.1", token)));

    assertEquals(500, failed.status);
    assertFalse(failed.body.contains(token));
    assertFalse(stderr.toString().contains(token), stderr.toString());
    assertTrue(stderr.toString().contains("could not write"));
  }

  private static Socket halfSent(int port, String start) throws IOException {
    Socket socket = new Socket("127.0.0.1", port);
    socket.getOutputStream().write(start.getBytes(StandardCharsets.ISO_8859_1));
    socket.getOutputStream().flush();
    return socket;
  }

  private static void assertClosedByServer(Socket socket) throws IOException {
    try {
      socket.getInputStream().transferTo(OutputStream.nullOutputStream());
    } catch (SocketException reset) {
      // closed with unread input: a reset is as good as end of stream
    }
  }

  private int start(String token) {
    return start(token, dir);
  }

  private int start(String token, Path directory) {
    HttpServer server = keep(ControlHttpServer.start("127.0.0.1", 0, token, directory));
    assertNotNull(server, stderr.toString());
    return server.getAddress().getPort();
  }

  private HttpServer keep(HttpServer server) {
    if (server != null) {
      servers.add(server);
    }
    return server;
  }

  private static Http.Response auth(int port, String value) throws IOException {
    return Http.send(port, "GET", "/state", null, "Host: evil.test", "Authorization: " + value);
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static Function<String, String> env(String port, String host, String token) {
    return name -> {
      if (ControlHttpServer.PORT_ENV.equals(name)) {
        return port;
      }
      return ControlHttpServer.HOST_ENV.equals(name) ? host : token;
    };
  }

  private static String properties(int from, int count) {
    StringBuilder body = new StringBuilder("{\"properties\":{");
    for (int i = from; i < from + count; i++) {
      body.append(i == from ? "" : ",").append("\"k").append(i).append("\":\"v\"");
    }
    return body.append("}}").toString();
  }

  private void assertOneLine(String fragment) {
    String text = stderr.toString(StandardCharsets.UTF_8);
    assertEquals(1, text.lines().count(), text);
    assertTrue(text.startsWith("[maxoperf] "), text);
    assertTrue(text.contains(fragment), text);
  }

  private Path state() {
    return dir.resolve("runtime.json");
  }

  private void write(String json) throws IOException {
    Files.writeString(state(), json);
  }
}
