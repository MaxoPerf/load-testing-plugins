package com.maxoperf.gatling;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Watches {@code $MAXOPERF_RUNTIME_DIR/runtime.json} and hands out the latest parsed state.
 *
 * <p><b>Why polling on read rather than a watcher thread.</b> A {@code WatchService} (or any daemon
 * thread) is a lifecycle this class cannot own: it lives inside a Gatling JVM it does not start or
 * stop, and a thread that outlives the simulation would delay its shutdown invisibly. Instead the
 * read path itself refreshes at most once per {@link #DEFAULT_POLL_MS}: one read of a
 * sub-kilobyte file per interval for the whole JVM, whoever happens to ask first. There is nothing
 * to start and nothing to stop.
 *
 * <p><b>Once observed, never un-observed.</b> A failed refresh (file absent, torn read, garbage)
 * keeps the previous state rather than reverting to "no state". Reverting would silently drop the
 * run back to its start-time profile, and the only symptom would be load that quietly stops
 * following the changes.
 */
final class RuntimeStateSource {

  /** Used when neither the system property nor the environment variable is set. */
  static final String DEFAULT_DIR = "/work/artifacts/maxoperf-runtime";

  static final String RUNTIME_STATE_FILENAME = "runtime.json";
  /** Explicit override, highest precedence — used by tests and by a relocated artifacts dir. */
  static final String DIR_SYSTEM_PROPERTY = "maxoperf.runtime.dir";
  static final String DIR_ENV_VAR = "MAXOPERF_RUNTIME_DIR";
  static final String POLL_SYSTEM_PROPERTY = "maxoperf.runtime.poll.ms";
  static final long DEFAULT_POLL_MS = 250L;
  static final long MIN_POLL_MS = 10L;

  private final Path file;
  private final LongSupplier clock;
  private final long pollMs;
  private final AtomicLong nextRefreshAt = new AtomicLong(Long.MIN_VALUE);

  private volatile RuntimeState current;
  private volatile String lastError;

  RuntimeStateSource(Path directory, LongSupplier clock, long pollMs) {
    this.file = directory.resolve(RUNTIME_STATE_FILENAME);
    this.clock = clock;
    this.pollMs = Math.max(MIN_POLL_MS, pollMs);
  }

  /**
   * The production wiring: system property, then environment, then the compiled-in default.
   *
   * <p>The poll gate runs on {@code nanoTime}, not on the wall clock. {@code currentTimeMillis} can
   * jump BACKWARDS — an NTP step, a VM resume, a container clock sync — and this gate stores an
   * absolute "next refresh at" instant, so a backwards jump of an hour freezes live control for an
   * hour with no error anywhere: the file updates, the helper keeps serving the cached state, and
   * the writer sees nothing wrong. {@code nanoTime} is monotonic by contract and is the only correct
   * clock for measuring an elapsed interval.
   */
  static RuntimeStateSource fromEnvironment() {
    return new RuntimeStateSource(
        Paths.get(resolveDirectory()),
        () -> System.nanoTime() / 1_000_000L,
        resolvePollMs());
  }

  static String resolveDirectory() {
    String fromProperty = trimToNull(readSystemProperty(DIR_SYSTEM_PROPERTY));
    if (fromProperty != null) {
      return fromProperty;
    }
    String fromEnv = trimToNull(readEnv(DIR_ENV_VAR));
    if (fromEnv != null) {
      return fromEnv;
    }
    return DEFAULT_DIR;
  }

  private static long resolvePollMs() {
    String raw = trimToNull(readSystemProperty(POLL_SYSTEM_PROPERTY));
    if (raw == null) {
      return DEFAULT_POLL_MS;
    }
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException e) {
      return DEFAULT_POLL_MS;
    }
  }

  Path file() {
    return file;
  }

  String lastError() {
    return lastError;
  }

  /** Latest state, or {@code null} when no document has ever been read successfully. */
  RuntimeState current() {
    maybeRefresh();
    return current;
  }

  private void maybeRefresh() {
    long now = clock.getAsLong();
    long due = nextRefreshAt.get();
    // Skip only while `now` is inside the window this gate actually scheduled. A plain `now < due`
    // trusts the clock never to move backwards: one step back of an hour (NTP, VM resume, an
    // injected clock) then parks `due` an hour in the future and FREEZES live control for that
    // hour — the file updates, the helper keeps serving the cached state, and the writer sees nothing
    // wrong. Anything further back than one poll interval is a clock jump, not a wait, and the
    // right response is to read now and re-anchor the window. The production clock is monotonic
    // (see `fromEnvironment`) so this is belt and braces, but it is the half that can be tested.
    if (due != Long.MIN_VALUE && now < due && (due - now) <= pollMs) {
      return;
    }
    // Exactly one caller per interval performs the read; every other caller returns the volatile
    // snapshot immediately. Losing the CAS is the common case under load and must not block.
    if (!nextRefreshAt.compareAndSet(due, now + pollMs)) {
      return;
    }
    refreshNow();
  }

  /** Visible for tests: refresh regardless of the poll interval. */
  void refreshNow() {
    try {
      byte[] bytes = Files.readAllBytes(file);
      RuntimeState parsed = RuntimeState.parse(new String(bytes, StandardCharsets.UTF_8));
      if (parsed == null) {
        lastError = "unparseable " + file;
        return;
      }
      current = parsed;
      lastError = null;
    } catch (Exception e) {
      // The file does not exist until the first revision is applied, which is the NORMAL state for
      // most of most runs — so this is recorded, never logged per call and never thrown.
      lastError = e.toString();
    }
  }

  private static String readSystemProperty(String key) {
    try {
      return System.getProperty(key);
    } catch (SecurityException e) {
      return null;
    }
  }

  private static String readEnv(String key) {
    try {
      return System.getenv(key);
    } catch (SecurityException e) {
      return null;
    }
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
