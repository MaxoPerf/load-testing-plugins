package it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.maxoperf.gatling.Http;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A real Gatling process, steered while it runs. */
class GatlingProcessIT {

  /** Real responses and files, validated against specs/schemas by test.sh. */
  private static final Path CONTRACT = Paths.get("target", "contract");

  @TempDir Path dir;

  private Process gatling;
  private int port;

  @AfterEach
  void kill() throws InterruptedException {
    if (gatling != null) {
      gatling.destroyForcibly().waitFor();
    }
  }

  @Test
  void patchChangesRunningSimulation() throws Exception {
    startGatling();
    await("all five users sending", () -> users(lines()).size() == 5);

    save("state-empty.json", ok(Http.get(port)));
    save("patch-pause.json", "{\"paused\":true}");
    save("state-paused.json", ok(Http.patch(port, "{\"paused\":true}")));
    Thread.sleep(1_500); // one poll interval plus in-flight requests
    int whilePaused = lines().size();
    Thread.sleep(2_000);
    assertEquals(whilePaused, lines().size(), "requests while paused");

    String change = "{\"paused\":false,\"virtualUsers\":2,\"properties\":{\"flavor\":\"b\"}}";
    save("patch-resume.json", change);
    save("state-resumed.json", ok(Http.patch(port, change)));
    save("runtime-patched.json", Files.readString(dir.resolve("runtime").resolve("runtime.json")));
    Thread.sleep(1_500);
    int resumedAt = lines().size();
    Thread.sleep(2_000);
    List<String> after = lines().subList(resumedAt, lines().size());
    assertEquals(Set.of("user=1", "user=2"), users(after), after.toString());
    assertTrue(after.stream().allMatch(line -> line.endsWith("flavor=b")), after.toString());

    error("error-400.json", 400, Http.patch(port, "{\"vus\":1}"));
    error("error-403.json", 403, Http.send(port, "GET", "/state", null, "Host: evil.test"));
    error("error-404.json", 404, Http.send(port, "GET", "/x", null, "Host: localhost"));
    error("error-405.json", 405, Http.send(port, "PUT", "/state", "{}", "Host: localhost"));
    error("error-413.json", 413, Http.patch(port, " ".repeat(70_000)));
    error("error-415.json", 415, Http.send(port, "PATCH", "/state", "{}", "Host: localhost"));

    ok(Http.patch(port, "{\"properties\":{\"stop\":\"true\"}}"));
    assertExit();
  }

  @Test
  void markerKeepsEndpointOff() throws Exception {
    Path runtime = Files.createDirectories(dir.resolve("runtime"));
    Files.createFile(runtime.resolve("externally-managed"));
    startGatling();
    await("requests", () -> !lines().isEmpty());

    assertThrows(ConnectException.class, () -> Http.patch(port, "{\"paused\":true}"));

    // The external writer still steers the run through the file.
    Path temp = runtime.resolve("runtime.tmp");
    Files.writeString(temp, "{\"revision\":1,\"properties\":{\"stop\":\"true\"}}");
    Files.move(temp, runtime.resolve("runtime.json"), StandardCopyOption.ATOMIC_MOVE);
    assertExit();
    assertTrue(output().contains("externally managed"), output());
  }

  private void startGatling() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    ProcessBuilder builder =
        new ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                System.getProperty("jacoco.child.agent"),
                "-Xmx512m",
                "-Dit.marker=" + dir.resolve("marker.log"),
                "-Dit.target.port=" + System.getenv("TESTKIT_HTTP_PORT"),
                "-cp",
                System.getProperty("java.class.path"),
                "io.gatling.app.Gatling",
                "-nr",
                "-s",
                LiveControlSimulation.class.getName(),
                "-rf",
                "target/gatling")
            .redirectErrorStream(true)
            .redirectOutput(dir.resolve("gatling.log").toFile());
    builder.environment().put("MAXOPERF_RUNTIME_DIR", dir.resolve("runtime").toString());
    builder.environment().put("MAXOPERF_LIVE_CONTROLS_HTTP_PORT", "" + port);
    gatling = builder.start();
  }

  private void assertExit() throws InterruptedException {
    assertTrue(gatling.waitFor(60, TimeUnit.SECONDS), "Gatling did not finish:\n" + output());
    assertEquals(0, gatling.exitValue(), output());
  }

  private void await(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (!condition.getAsBoolean()) {
      assertTrue(
          gatling.isAlive() && System.nanoTime() < deadline, "no " + what + ":\n" + output());
      Thread.sleep(100);
    }
  }

  private List<String> lines() {
    Path marker = dir.resolve("marker.log");
    try {
      return Files.exists(marker) ? Files.readAllLines(marker) : List.of();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private String output() {
    try {
      return Files.readString(dir.resolve("gatling.log"));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static Set<String> users(List<String> lines) {
    return lines.stream().map(line -> line.split(" ")[0]).collect(Collectors.toSet());
  }

  private static String ok(Http.Response response) {
    assertEquals(200, response.status, response.body);
    return response.body;
  }

  private static void error(String name, int status, Http.Response response) throws IOException {
    assertEquals(status, response.status, response.body);
    save(name, response.body);
  }

  private static void save(String name, String json) throws IOException {
    Files.createDirectories(CONTRACT);
    Files.writeString(CONTRACT.resolve(name), json);
  }
}
