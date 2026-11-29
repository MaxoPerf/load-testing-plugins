import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The plugin inside a real Gatling process. The simulations assert the request counts. */
class GatlingProcessIT {

  private static final String KEY = "sk-it-secret-0123456789";

  @TempDir Path dir;

  @Test
  void javaSimulation() throws Exception {
    String output = gatling("it.LlmSimulation", "logback-test.xml", false);

    List<String> lines = marker();
    assertEquals(5, lines.size(), lines.toString());
    String number = "Long:\\d+";
    String decimal = "Double:[\\d.E-]+";
    assertTrue(
        lines.get(0)
            .matches(
                "ok failed=false duration_ms=" + number + " ttft_ms=" + number
                    + " input_tokens=Long:7 output_tokens=Long:5 inter_token_latency_ms=" + decimal
                    + " output_tokens_per_second=" + decimal),
        lines.get(0));
    // Everything from the successful call is gone after a failed one.
    assertTrue(
        lines.get(1).matches("truncated failed=true duration_ms=" + number + " error_code=String:stream_truncated"),
        lines.get(1));
    assertTrue(
        lines.get(2).matches("http-500 failed=true duration_ms=" + number + " error_code=String:http_500"),
        lines.get(2));
    for (String message :
        new String[] {
          "config_error: invalid_request_header",
          "config_error: invalid_url",
          "config_error: invalid_extra_body",
          "noSuchAttribute"
        }) {
      assertTrue(output.contains(message), message + " missing:\n" + output);
    }
    assertFalse(output.contains(KEY), output);
  }

  @Test
  void scalaSimulationEnvRow() throws Exception {
    String output = gatling("it.LlmScalaSimulation", "logback-debug.xml", true);

    assertEquals(
        List.of(
            "ok ttft_ms input_tokens output_tokens",
            "truncated error_code",
            "anthropic ttft_ms input_tokens output_tokens"),
        marker());
    assertTrue(output.contains("DEBUG"), output);
    assertFalse(output.contains(KEY), "API key in the output");
  }

  @Test
  void interruptedCallNotRecorded() throws Exception {
    gatling("it.LlmSimulation", "logback-test.xml", false, "-Dit.mode=hang");
    // The user never got past the hanging call; the simulation asserts it logged no sample.
    assertTrue(marker().isEmpty(), marker().toString());
  }

  private List<String> marker() throws IOException {
    Path marker = dir.resolve("marker.log");
    return Files.exists(marker) ? Files.readAllLines(marker) : List.of();
  }

  private String gatling(String simulation, String logback, boolean envRow, String... options)
      throws Exception {
    List<String> command =
        new ArrayList<>(
            List.of(
                System.getProperty("java.home") + "/bin/java",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                System.getProperty("jacoco.child.agent"),
                "-Xmx512m",
                "-Dlogback.configurationFile=" + logback,
                "-Dit.marker=" + dir.resolve("marker.log"),
                "-Dit.target.port=" + System.getenv("TESTKIT_HTTP_PORT")));
    command.addAll(List.of(options));
    command.addAll(
        List.of(
            "-cp",
            System.getProperty("java.class.path"),
            "io.gatling.app.Gatling",
            "-nr",
            "-s",
            simulation,
            "-rf",
            "target/gatling"));
    Path log = dir.resolve("gatling.log");
    ProcessBuilder builder =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
    builder.environment().put("IT_API_KEY", KEY);
    builder.environment().remove("MAXOPERF_LLM_TTFT_ROW");
    if (envRow) {
      builder.environment().put("MAXOPERF_LLM_TTFT_ROW", "1");
    }
    Process process = builder.start();
    boolean exited = process.waitFor(90, TimeUnit.SECONDS);
    if (!exited) {
      process.destroyForcibly().waitFor();
    }
    String output = Files.readString(log);
    assertTrue(exited, "Gatling did not finish:\n" + output);
    // A failed simulation assertion gives a non-zero exit code.
    assertEquals(0, process.exitValue(), output);
    return output;
  }
}
