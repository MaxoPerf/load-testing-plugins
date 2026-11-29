package it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real Gatling processes against the testkit. Each simulation asserts its samples per request name,
 * so exit code 0 means the expected samples were recorded and nothing else.
 */
class GatlingProcessIT {

  private static final String JAVA = GrpcSimulation.class.getName();

  /** Dependencies the -all jar must bring itself. */
  private static final List<String> BUNDLED =
      List.of("/io/grpc/", "/com/google/protobuf/", "/com/google/guava/", "/com/google/api/grpc/",
          "/io/perfmark/", "/com/google/code/gson/", "/com/google/android/", "/org/codehaus/mojo/");

  @TempDir Path dir;

  @Test
  void fourCallTypesJava() throws Exception {
    Run run = gatling(JAVA, "four");

    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of("unary=hi 1", "client=abc", "serverMessages=3", "bidiMessages=2", "failed=false",
            "streamsLeft=false"),
        run.values);
  }

  @Test
  void fourCallTypesScala() throws Exception {
    Run run = gatling("it.GrpcScalaSimulation", "scala");

    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of("unary=hi", "auth=Bearer abc", "client=ab", "failed=false", "streamsLeft=false"),
        run.values);
  }

  /** A status check whose condition is false did not run: the default one still applies. */
  @Test
  void conditionalStatusChecks() throws Exception {
    Run run = gatling("it.GrpcScalaRegressionSimulation", "conditional");

    assertEquals(0, run.exit, run.output);
  }

  @Test
  void nextMessageWithoutMessageCheck() throws Exception {
    Run run = gatling("it.GrpcScalaRegressionSimulation", "next");

    assertEquals(0, run.exit, run.output);
    assertFalse(run.log.contains("DEADLINE_EXCEEDED"), run.log);
  }

  @Test
  void tlsAndMtls() throws Exception {
    Run run = gatling(JAVA, "tls");

    assertEquals(0, run.exit, run.output);
    assertTrue(run.log.contains("UNAVAILABLE: "), run.log);
  }

  @Test
  void metadataDeadlineAndFailCode() throws Exception {
    Run run = gatling(JAVA, "meta");

    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of("auth=Bearer abc", "failedAfterStream=true", "streamLeft=false",
            "failedAfterRejected=true"),
        run.values);
    // simulation.log keeps only OK/KO and the message, so the message names the status
    assertTrue(run.log.contains("DEADLINE_EXCEEDED: "), run.log);
    assertTrue(run.log.contains("NOT_FOUND: "), run.log);
    assertTrue(run.log.contains("OK: message rejected"), run.log);
    assertFalse(run.log.contains("mock failure"), run.log);
  }

  @Test
  void clientStreamServerFailsEarly() throws Exception {
    Run run = gatling(JAVA, "early");

    assertEquals(0, run.exit, run.output);
    assertTrue(run.log.contains("NOT_FOUND: "), run.log);
  }

  @Test
  void interruptedCallNotRecorded() throws Exception {
    Run run = gatling(JAVA, "interrupted");

    assertEquals(0, run.exit, run.output);
    assertFalse(run.log.contains("UNAVAILABLE"), run.log);
    assertFalse(run.log.contains("CANCELLED"), run.log);
  }

  @Test
  void debugLoggingHidesToken() throws Exception {
    Path logback = dir.resolve("logback-debug.xml");
    Files.writeString(
        logback,
        "<configuration>"
            + "<appender name=\"OUT\" class=\"ch.qos.logback.core.ConsoleAppender\">"
            + "<encoder><pattern>%logger %level %msg%n</pattern></encoder></appender>"
            + "<logger name=\"com.maxoperf\" level=\"DEBUG\"/>"
            + "<root level=\"WARN\"><appender-ref ref=\"OUT\"/></root>"
            + "</configuration>");

    Run run =
        gatling(JAVA, "debug", System.getProperty("java.class.path"),
            "-Dlogback.configurationFile=" + logback, "-Dit.token=s3cr3t-t0ken");

    assertEquals(0, run.exit, run.output);
    assertFalse(run.output.contains("s3cr3t-t0ken"), run.output);
    // the dumps really were printed, with the header they hide
    assertTrue(run.output.contains("authorization: <redacted>"), run.output);
    assertTrue(run.output.contains("gRPC stream completion:"), run.output);
    assertTrue(run.output.contains("Client Stream:"), run.output);
  }

  /** What a community user does: Gatling, the -all jar and their stubs, nothing else. */
  @Test
  void allJarOnPlainClasspath() throws Exception {
    List<String> classpath = new ArrayList<>();
    for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
      boolean plugin =
          entry.endsWith("/target/classes")
              || new File(entry).getName().startsWith("maxoperf-gatling-grpc");
      if (!plugin && BUNDLED.stream().noneMatch(entry::contains)) {
        classpath.add(entry);
      }
    }
    try (Stream<Path> files = Files.list(Path.of("target"))) {
      classpath.addAll(
          files.map(Path::toString).filter(f -> f.endsWith("-all.jar")).collect(Collectors.toList()));
    }
    String joined = String.join(File.pathSeparator, classpath);
    assertTrue(joined.contains("-all.jar"), joined);
    assertFalse(joined.contains("grpc-api"), joined);
    assertFalse(joined.contains("protobuf-java"), joined);

    Run run = gatling(JAVA, "four", joined);

    assertEquals(0, run.exit, run.output);
  }

  private static final class Run {
    int exit;
    String output;
    String log;
    List<String> values;
  }

  private Run gatling(String simulation, String name) throws Exception {
    return gatling(simulation, name, System.getProperty("java.class.path"));
  }

  private Run gatling(String simulation, String name, String classpath, String... options)
      throws Exception {
    Path out = dir.resolve(name + ".values");
    Path output = dir.resolve(name + ".out");
    Path results = dir.resolve("results");
    List<String> command =
        new ArrayList<>(
            Arrays.asList(
                System.getProperty("java.home") + "/bin/java",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                System.getProperty("jacoco.child.agent"),
                "-Xmx512m",
                "-Dit.case=" + name,
                "-Dit.out=" + out,
                "-Dit.certs=/certs",
                "-Dit.grpc.port=" + env("TESTKIT_GRPC_PORT"),
                "-Dit.grpc.tls.port=" + env("TESTKIT_GRPC_TLS_PORT"),
                "-Dit.grpc.mtls.port=" + env("TESTKIT_GRPC_MTLS_PORT")));
    command.addAll(Arrays.asList(options));
    command.addAll(
        Arrays.asList(
            "-cp", classpath, "io.gatling.app.Gatling", "-nr", "-s", simulation, "-rf",
            results.toString()));
    Process process =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
    boolean finished = process.waitFor(60, TimeUnit.SECONDS);
    if (!finished) {
      process.destroyForcibly().waitFor();
    }

    Run run = new Run();
    run.output = Files.readString(output, StandardCharsets.UTF_8);
    assertTrue(finished, "Gatling did not finish:\n" + run.output);
    run.exit = process.exitValue();
    run.values = Files.exists(out) ? Files.readAllLines(out) : List.of();
    run.log = simulationLog(results, run.output);
    return run;
  }

  // text in Gatling 3.9, binary with plain strings in later versions
  private static String simulationLog(Path results, String output) throws IOException {
    assertTrue(Files.isDirectory(results), output);
    try (Stream<Path> files = Files.walk(results)) {
      return files
          .filter(file -> file.getFileName().toString().equals("simulation.log"))
          .map(
              file -> {
                try {
                  return Files.readString(file, StandardCharsets.ISO_8859_1);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              })
          .collect(Collectors.joining());
    }
  }

  private static String env(String name) {
    String value = System.getenv(name);
    assertTrue(value != null, name + " is not set: run through scripts/test.sh");
    return value;
  }
}
