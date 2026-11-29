package com.maxoperf.gatling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The endpoint must never keep the JVM alive, and starting it during class init must not hang. */
class DaemonExitIT {

  /** Returns from main without System.exit, after the dispatcher and handler threads exist. */
  public static final class Child {
    public static void main(String[] args) throws IOException {
      System.out.println("vus=" + MaxoPerf.vus());
      Http.Response response = Http.get(Integer.parseInt(args[0]));
      System.out.println("status=" + response.status);
    }
  }

  @TempDir Path dir;

  @Test
  void jvmExitsWithTheEndpointRunning() throws Exception {
    int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    Path log = dir.resolve("child.log");
    ProcessBuilder builder =
        new ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                System.getProperty("jacoco.child.agent"),
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName(),
                "" + port)
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("MAXOPERF_RUNTIME_DIR", dir.resolve("runtime").toString());
    builder.environment().put("MAXOPERF_LIVE_CONTROLS_HTTP_PORT", "" + port);

    Process child = builder.start();
    boolean exited = child.waitFor(10, TimeUnit.SECONDS);
    if (!exited) {
      child.destroyForcibly().waitFor();
    }

    String output = Files.readString(log);
    assertTrue(exited, "JVM still running after 10 s:\n" + output);
    assertEquals(0, child.exitValue(), output);
    assertTrue(output.contains("[maxoperf] control endpoint listening on 127.0.0.1:" + port), output);
    assertTrue(output.contains("status=200"), output);
  }
}
