package com.maxoperf.gatling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The read side: fallbacks, polling, gates, pacing and the start-time profile. */
class MaxoPerfTest {

  @TempDir Path dir;

  private final long[] clock = {1_000L};

  @AfterEach
  void restore() {
    MaxoPerf.resetForTesting();
  }

  @Test
  void missingFileFallsBackToStartTimeValuesNeverZero() {
    use(StartupProfile.of(25, 10d));

    assertEquals(25, MaxoPerf.vus());
    assertEquals(10d, MaxoPerf.throughputRps());
    assertFalse(MaxoPerf.paused());
    assertEquals(0L, MaxoPerf.revision());
    assertTrue(MaxoPerf.admitted(25L));
    assertTrue(MaxoPerf.admitted());
  }

  @Test
  void missingFileWithNoStartTimeValuesIsUnbounded() {
    use(StartupProfile.of(MaxoPerf.VUS_UNBOUNDED, 0d));

    assertEquals(MaxoPerf.VUS_UNBOUNDED, MaxoPerf.vus());
    assertTrue(MaxoPerf.admitted(1_000_000L));
    assertEquals(0L, MaxoPerf.paceMillis());
    assertTrue(MaxoPerf.pace().isZero());
  }

  @Test
  void liveStateOverridesStartTimeValues() throws Exception {
    writeState(7, "{\"a\":\"b\"}", "100", "50", false);
    use(StartupProfile.of(25, 10d));

    assertEquals(100, MaxoPerf.vus());
    assertEquals(50d, MaxoPerf.throughputRps());
    assertEquals(7L, MaxoPerf.revision());
    assertEquals("b", MaxoPerf.property("a", "<missing>"));
  }

  @Test
  void revisionChangeIsPickedUpAfterThePollInterval() throws Exception {
    writeState(1, "{}", "10", "null", false);
    use(StartupProfile.of(25, 0d));
    assertEquals(10, MaxoPerf.vus());

    writeState(2, "{}", "20", "null", false);
    assertEquals(10, MaxoPerf.vus());
    assertEquals(1L, MaxoPerf.revision());

    tick();
    assertEquals(20, MaxoPerf.vus());
    assertEquals(2L, MaxoPerf.revision());
  }

  @Test
  void unreadableDocumentKeepsTheLastGoodState() throws Exception {
    writeState(3, "{}", "80", "null", false);
    RuntimeStateSource source = use(StartupProfile.of(25, 0d));
    assertEquals(80, MaxoPerf.vus());

    write("{\"revision\": 4, \"virtu");
    tick();
    assertEquals(80, MaxoPerf.vus());
    assertNotNull(source.lastError());
    assertTrue(MaxoPerf.describe().contains("lastReadError="));

    Files.delete(dir.resolve("runtime.json"));
    tick();
    assertEquals(80, MaxoPerf.vus());

    writeState(5, "{}", "90", "null", false);
    tick();
    assertEquals(90, MaxoPerf.vus());
    assertNull(source.lastError());
  }

  @Test
  void pausedClosesTheGateWithoutStoppingTheRun() throws Exception {
    writeState(1, "{}", "100", "null", true);
    use(StartupProfile.of(25, 0d));

    assertTrue(MaxoPerf.paused());
    assertFalse(MaxoPerf.admitted(1L));
    assertFalse(MaxoPerf.admitted());
    assertEquals(100, MaxoPerf.vus());

    writeState(2, "{}", "100", "null", false);
    tick();
    assertTrue(MaxoPerf.admitted(100L));
    assertFalse(MaxoPerf.paused());
  }

  @Test
  void propertiesResolveLiveThenStartTimeThenDefault() throws Exception {
    writeState(1, "{\"feature.flag.x\":\"on\",\"numeric\":3,\"half\":0.5}", "null", "null", false);
    use(StartupProfile.of(25, 0d));
    System.setProperty("maxoperf.selftest.startprop", "from-system-property");
    try {
      assertEquals("on", MaxoPerf.property("feature.flag.x", "off"));
      assertEquals("3", MaxoPerf.property("numeric", ""));
      assertEquals("0.5", MaxoPerf.property("half", ""));
      assertEquals("off", MaxoPerf.property("feature.flag.y", "off"));
      assertFalse(MaxoPerf.property("feature.flag.y").isPresent());
      assertEquals(
          Optional.of("from-system-property"), MaxoPerf.property("maxoperf.selftest.startprop"));
      assertFalse(MaxoPerf.property(null).isPresent());
      assertFalse(MaxoPerf.property("").isPresent());
      // Environment, by literal key and by UPPER_SNAKE form.
      assertEquals(System.getenv("PATH"), MaxoPerf.property("PATH", ""));
      assertEquals(System.getenv("PATH"), MaxoPerf.property("path", ""));
    } finally {
      System.clearProperty("maxoperf.selftest.startprop");
    }
  }

  @Test
  void paceIsDerivedFromTheRateAndTheAdmittedUserCount() throws Exception {
    writeState(1, "{}", "100", "50", false);
    use(StartupProfile.of(25, 0d));
    assertEquals(2_000L, MaxoPerf.paceMillis());
    assertEquals(2_000L, MaxoPerf.pace().toMillis());

    writeState(2, "{}", "100", "0", false);
    tick();
    assertEquals(0L, MaxoPerf.paceMillis());

    writeState(3, "{}", "100", "0.001", false);
    tick();
    assertEquals(MaxoPerf.MAX_PACE_MILLIS, MaxoPerf.paceMillis());
  }

  @Test
  void unknownUserCountIsNotPacedAtAll() throws Exception {
    writeState(1, "{}", "null", "50", false);
    use(StartupProfile.of(MaxoPerf.VUS_UNBOUNDED, 0d));

    assertEquals(50d, MaxoPerf.throughputRps());
    assertEquals(0L, MaxoPerf.paceDenominator());
    assertEquals(0L, MaxoPerf.paceMillis());
    assertTrue(MaxoPerf.describe().contains("not paced"));

    use(StartupProfile.of(200, 0d));
    assertEquals(4_000L, MaxoPerf.paceMillis());
    assertEquals(200L, MaxoPerf.paceDenominator());
    assertFalse(MaxoPerf.describe().contains("not paced"));
  }

  @Test
  void aBackwardsClockStepDoesNotFreezeControl() throws Exception {
    clock[0] = 1_000_000L;
    writeState(1, "{}", "10", "null", false);
    use(StartupProfile.of(25, 0d));
    assertEquals(10, MaxoPerf.vus());

    writeState(2, "{}", "20", "null", false);
    clock[0] -= 3_600_000L;
    assertEquals(20, MaxoPerf.vus());

    writeState(3, "{}", "30", "null", false);
    assertEquals(20, MaxoPerf.vus());
    tick();
    assertEquals(30, MaxoPerf.vus());
  }

  @Test
  void deeplyNestedDocumentIsRefusedNotStackOverflowed() throws Exception {
    String deep = "[".repeat(200_000);
    assertThrows(Json.JsonException.class, () -> Json.parse(deep));

    writeState(6, "{}", "77", "null", false);
    RuntimeStateSource source = use(StartupProfile.of(25, 0d));
    assertEquals(77, MaxoPerf.vus());

    write(deep);
    tick();
    assertEquals(77, MaxoPerf.vus());
    assertNotNull(source.lastError());
    assertTrue(Json.MAX_DEPTH >= 8);
  }

  @Test
  void admissionGateTracksTheTarget() throws Exception {
    writeState(1, "{}", "3", "null", false);
    use(StartupProfile.of(1_000, 0d));

    assertTrue(MaxoPerf.admitted(1L));
    assertTrue(MaxoPerf.admitted(3L));
    assertFalse(MaxoPerf.admitted(4L));
    assertFalse(MaxoPerf.admitted(0L));

    writeState(2, "{}", "4", "null", false);
    tick();
    assertTrue(MaxoPerf.admitted(4L));

    writeState(3, "{}", "0", "null", false);
    tick();
    assertFalse(MaxoPerf.admitted(1L));
    assertFalse(MaxoPerf.admitted());
  }

  @Test
  void startTimeProfileReadsTaurusSystemProperties() {
    System.setProperty("peakLoad", "42");
    System.setProperty("throughput", "7.5");
    try {
      StartupProfile profile = StartupProfile.fromEnvironment();
      assertEquals(42, profile.vus());
      assertEquals(7.5d, profile.throughputRps());
      assertEquals(42, profile.paceDenominator());
      assertTrue(profile.toString().contains("vus=42"));
    } finally {
      System.clearProperty("peakLoad");
      System.clearProperty("throughput");
    }
    System.setProperty("maxoperf.vus", "8");
    System.setProperty("maxoperf.throughput", "2");
    System.setProperty("peakLoad", "42");
    try {
      assertEquals(8, StartupProfile.fromEnvironment().vus());
      assertEquals(2d, StartupProfile.fromEnvironment().throughputRps());
    } finally {
      System.clearProperty("maxoperf.vus");
      System.clearProperty("maxoperf.throughput");
      System.clearProperty("peakLoad");
    }
    StartupProfile empty = StartupProfile.fromEnvironment();
    assertEquals(MaxoPerf.VUS_UNBOUNDED, empty.vus());
    assertEquals(0d, empty.throughputRps());
    assertEquals(0, empty.paceDenominator());
    assertFalse(empty.vusKnown());
    assertTrue(empty.toString().contains("unbounded"));
  }

  /** Runs only in the surefire execution that sets the variables; absent variables fail it. */
  @Test
  @Tag("supervisorEnv")
  void startTimeProfileReadsTheExportedEnvironment() {
    String vus = System.getenv("MAXOPERF_START_VUS");
    String rps = System.getenv("MAXOPERF_START_THROUGHPUT_RPS");
    assertNotNull(vus, "MAXOPERF_START_VUS must be set for this execution");
    assertNotNull(rps, "MAXOPERF_START_THROUGHPUT_RPS must be set for this execution");
    System.setProperty("peakLoad", "3");
    try {
      StartupProfile profile = StartupProfile.fromEnvironment();
      assertEquals(Integer.parseInt(vus), profile.vus());
      assertNotEquals(3, profile.vus());
      assertEquals(Double.parseDouble(rps), profile.throughputRps());
      assertTrue(profile.paceDenominator() > 0);
    } finally {
      System.clearProperty("peakLoad");
    }
  }

  @Test
  void directoryResolutionPrefersPropertyThenEnvThenDefault() {
    assertEquals("/work/artifacts/maxoperf-runtime", RuntimeStateSource.DEFAULT_DIR);
    System.setProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY, "/tmp/override-dir");
    System.setProperty(RuntimeStateSource.POLL_SYSTEM_PROPERTY, "not-a-number");
    try {
      assertEquals("/tmp/override-dir", RuntimeStateSource.resolveDirectory());
      assertTrue(RuntimeStateSource.fromEnvironment().file().startsWith("/tmp/override-dir"));
      System.setProperty(RuntimeStateSource.POLL_SYSTEM_PROPERTY, "50");
      assertNotNull(RuntimeStateSource.fromEnvironment());
    } finally {
      System.clearProperty(RuntimeStateSource.DIR_SYSTEM_PROPERTY);
      System.clearProperty(RuntimeStateSource.POLL_SYSTEM_PROPERTY);
    }
    String fromEnv = System.getenv(RuntimeStateSource.DIR_ENV_VAR);
    assertEquals(
        fromEnv == null ? RuntimeStateSource.DEFAULT_DIR : fromEnv.trim(),
        RuntimeStateSource.resolveDirectory());
  }

  private RuntimeStateSource use(StartupProfile startup) {
    LongSupplier supplier = () -> clock[0];
    RuntimeStateSource source =
        new RuntimeStateSource(dir, supplier, RuntimeStateSource.DEFAULT_POLL_MS);
    MaxoPerf.useForTesting(source, startup);
    return source;
  }

  private void tick() {
    clock[0] += RuntimeStateSource.DEFAULT_POLL_MS + 1;
  }

  /** The document shape writers use: {@code revision} first. */
  private void writeState(long revision, String properties, String vus, String rps, boolean paused)
      throws Exception {
    write(
        "{\"revision\":" + revision + ",\"updatedAtUnixMs\":1234567890,\"properties\":" + properties
            + ",\"virtualUsers\":" + vus + ",\"throughputRps\":" + rps + ",\"paused\":" + paused
            + ",\"files\":[]}");
  }

  private void write(String json) throws Exception {
    Path tmp = dir.resolve("runtime.json.tmp");
    Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
    Files.move(tmp, dir.resolve("runtime.json"), StandardCopyOption.REPLACE_EXISTING);
  }
}
