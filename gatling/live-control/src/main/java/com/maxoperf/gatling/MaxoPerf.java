package com.maxoperf.gatling;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Live control for Gatling: the object a simulation opts in to.
 *
 * <p>Gatling open source has no runtime injection API: a running injection profile cannot be changed
 * from outside. What can be done is to give the simulation a live value to read. A simulation that
 * reads this class follows changes to virtual users, request rate, pause and properties within
 * {@link RuntimeStateSource#DEFAULT_POLL_MS} ms; one that ignores it is unaffected by the jar being
 * on the classpath. Changes come from {@code runtime.json}, written by any tool or by the optional
 * HTTP endpoint (see the README), which starts on first use of this class.
 *
 * <h2>The safety property that matters</h2>
 *
 * Every accessor falls back to the value the run started with, and where that is unknown to
 * "unbounded", never to zero. {@code runtime.json} does not exist until the first live change is
 * applied, so reading {@code 0} on a missing file would silently generate no load at all. See
 * {@link StartupProfile}.
 *
 * <h2>Usage (Scala DSL)</h2>
 *
 * <pre>{@code
 * import com.maxoperf.gatling.MaxoPerf
 *
 * val scn = scenario("live-controlled").during(durationSec.seconds) {
 *   doIfOrElse(session => MaxoPerf.admitted(session.userId)) {
 *     pace(_ => MaxoPerf.paceMillis().millis).exec(http("GET /").get("/"))
 *   } {
 *     pause(1.second)
 *   }
 * }
 * setUp(scn.inject(atOnceUsers(maxPool)))
 * }</pre>
 *
 * <p><b>Read the value inside a lambda, not beside it.</b> {@code pace(MaxoPerf.paceMillis().millis)}
 * evaluates once, at construction, and freezes the very number live control exists to move;
 * {@code pace(_ => ...)} re-reads it every iteration. The same applies to every accessor here.
 *
 * <p>The class is plain Java with no dependencies, so the Scala, Java and Kotlin DSLs use it
 * identically.
 */
public final class MaxoPerf {

  /**
   * Returned by {@link #vus()} when neither a live target nor a start-time property is known.
   *
   * <p>"Unbounded" is the deliberate answer, and it is chosen for its failure direction: an
   * unbounded target admits every injected user and paces nothing, which is exactly how the
   * simulation behaves with no helper at all. The opposite default — zero — would stop the load.
   */
  public static final int VUS_UNBOUNDED = Integer.MAX_VALUE;

  /** Upper bound on a derived pace, so an absurd RPS target cannot park a user for a week. */
  static final long MAX_PACE_MILLIS = 3_600_000L;

  private static volatile RuntimeStateSource source = createSource();
  private static volatile StartupProfile startup = createStartupProfile();

  static {
    try {
      ControlHttpServer.startIfConfigured();
    } catch (Throwable e) {
      // Also covers a JRE without the jdk.httpserver module. A static initializer that throws
      // would leave this class unusable for the whole JVM and fail the simulation.
      System.err.println("[maxoperf] control endpoint not started: " + e);
    }
  }

  private MaxoPerf() {}

  /**
   * The virtual-user target this simulation should currently have doing work.
   *
   * <p>This is the target for this JVM; the simulation must not divide it further.
   *
   * @return a live target, else the start-time target, else {@link #VUS_UNBOUNDED}. Never negative.
   */
  public static int vus() {
    RuntimeState state = state();
    if (state != null && state.virtualUsers() != null) {
      int live = state.virtualUsers().intValue();
      return live < 0 ? 0 : live;
    }
    return startup().vus();
  }

  /**
   * The request rate target of this JVM, in requests per second.
   *
   * @return a live target, else the start-time target, else {@code 0} — which means UNLIMITED (no
   *     pacing), never "stopped".
   */
  public static double throughputRps() {
    RuntimeState state = state();
    if (state != null && state.throughputRps() != null) {
      double live = state.throughputRps().doubleValue();
      return live < 0 ? 0d : live;
    }
    return startup().throughputRps();
  }

  /**
   * How long one admitted user's iteration must take to reach {@link #throughputRps()}.
   *
   * <p>{@code pace = admittedUsers / rps}: with the documented admission gate the number of users
   * doing work IS {@link #vus()}, so the total rate is {@code vus / pace}. A zero or unknown rate
   * returns {@link Duration#ZERO} — no pacing, full speed — because the alternative (a long pace on
   * an unknown rate) would throttle a run nobody asked to throttle.
   */
  public static Duration pace() {
    return Duration.ofMillis(paceMillis());
  }

  /** {@link #pace()} in milliseconds — the Scala-friendly form ({@code MaxoPerf.paceMillis.millis}). */
  public static long paceMillis() {
    double rps = throughputRps();
    if (rps <= 0d || Double.isNaN(rps) || Double.isInfinite(rps)) {
      return 0L;
    }
    long denominator = paceDenominator();
    if (denominator <= 0L) {
      // The rate is known and the number of users sharing it is NOT, so there is no pace to
      // derive — and the helper does not invent one. The denominator used to fall back to 1, which
      // paces each user as though it were alone: a pool of 200 users then produces 200 × the
      // requested rate, turning a rate LIMIT into a rate MULTIPLIER on exactly the control an
      // operator uses to shed load. Returning 0 (no pacing) is the same behaviour the simulation
      // has with no helper on the classpath at all, and it is reported by {@link #describe()}
      // rather than being silently substituted for the operator's number.
      //
      // Declare the pool size with MAXOPERF_START_VUS or -DpeakLoad (see StartupProfile) to
      // avoid this branch.
      return 0L;
    }
    double millis = 1000d * denominator / rps;
    if (millis <= 0d || Double.isNaN(millis)) {
      return 0L;
    }
    return Math.min(Math.round(millis), MAX_PACE_MILLIS);
  }

  /**
   * How many users the requested rate is shared between: the live target, else the start-time
   * target, else {@code 0} — UNKNOWN, never a stand-in value.
   */
  static long paceDenominator() {
    int target = vus();
    if (target != VUS_UNBOUNDED && target > 0) {
      return (long) target;
    }
    return (long) startup().paceDenominator();
  }

  /**
   * A live property, falling back to the JVM system property and then to the
   * environment (both the literal key and its {@code UPPER_SNAKE} form).
   *
   * <p>Read it PER ITERATION — a value captured into a {@code val} at construction can never change.
   */
  public static Optional<String> property(String key) {
    if (key == null || key.isEmpty()) {
      return Optional.empty();
    }
    RuntimeState state = state();
    if (state != null) {
      Map<String, String> properties = state.properties();
      String live = properties.get(key);
      if (live != null) {
        return Optional.of(live);
      }
    }
    String fromProperty = StartupProfile.systemProperty(key);
    if (fromProperty != null) {
      return Optional.of(fromProperty);
    }
    String fromEnv = StartupProfile.env(key);
    if (fromEnv != null) {
      return Optional.of(fromEnv);
    }
    String upperSnake = toUpperSnake(key);
    if (!upperSnake.equals(key)) {
      String fromUpperEnv = StartupProfile.env(upperSnake);
      if (fromUpperEnv != null) {
        return Optional.of(fromUpperEnv);
      }
    }
    return Optional.empty();
  }

  /** {@link #property(String)} with a default — the form most scenarios want. Never returns null. */
  public static String property(String key, String defaultValue) {
    return property(key).orElse(defaultValue);
  }

  /**
   * True while the run is paused.
   *
   * <p>A paused run is not a stopped run: the gate closes, admitted users idle, the simulation keeps
   * running and resumes where it was. A missing state file is NOT paused.
   */
  public static boolean paused() {
    RuntimeState state = state();
    return state != null && state.paused();
  }

  /**
   * The per-user admission gate — the exact concurrency control (pass {@code session.userId}).
   *
   * <p>Inject a fixed MAX POOL once ({@code atOnceUsers(maxPool)} / {@code rampUsers(maxPool)}) and
   * loop inside the scenario. User ids are then {@code 1..maxPool}, and admitting {@code userId <=
   * vus()} means exactly {@code vus()} users are doing work at any instant, changing within one
   * iteration of a live VU change. Users above the target idle; they are re-admitted the moment the
   * target rises, which is why the pool — not the target — is what gets injected.
   *
   * <p>This gate assumes that fixed pool. With an open injection profile that keeps creating users
   * ({@code constantUsersPerSec} for the whole run) the ids grow without bound and only the first
   * {@code vus()} users would ever be admitted — use a closed pool, or gate on your own index.
   */
  public static boolean admitted(long userId) {
    if (paused()) {
      return false;
    }
    int target = vus();
    if (target == VUS_UNBOUNDED) {
      return true;
    }
    return userId >= 1L && userId <= (long) target;
  }

  /**
   * The RUN-level gate: is any work supposed to be happening right now?
   *
   * <p>{@code !paused() && vus() != 0}. Use it where no per-user identity is available (a setup
   * block, a feeder, a custom action). It is deliberately NOT a per-user concurrency gate — for that
   * use {@link #admitted(long)}, which is the only form that makes the live VU target exact.
   */
  public static boolean admitted() {
    if (paused()) {
      return false;
    }
    int target = vus();
    return target == VUS_UNBOUNDED || target > 0;
  }

  /** The revision of the last applied change, or {@code 0} when none has been applied yet. */
  public static long revision() {
    RuntimeState state = state();
    return state == null ? 0L : state.revision();
  }

  /** One-line diagnostic — log it from a simulation to see exactly what the helper is reading. */
  public static String describe() {
    RuntimeStateSource activeSource = source;
    RuntimeState state = state();
    int target = vus();
    StringBuilder sb = new StringBuilder("MaxoPerf[");
    sb.append("file=").append(activeSource == null ? "<none>" : activeSource.file());
    sb.append(", revision=").append(revision());
    sb.append(", vus=").append(target == VUS_UNBOUNDED ? "unbounded" : Integer.toString(target));
    sb.append(", throughputRps=").append(throughputRps());
    long denominator = paceDenominator();
    sb.append(", paceMillis=").append(paceMillis());
    if (denominator <= 0L && throughputRps() > 0d) {
      // The one case where a rate is set and NOT enforced. Naming it here is the difference between
      // an operator seeing "the rate control did nothing" and seeing why.
      sb.append(" (not paced: the number of users sharing the rate is undeclared — set ")
          .append(StartupProfile.VUS_ENV_VARS[0])
          .append(" or -DpeakLoad)");
    }
    sb.append(", paused=").append(paused());
    sb.append(", state=").append(state == null ? "start-time fallback" : state.toString());
    if (activeSource != null && activeSource.lastError() != null) {
      sb.append(", lastReadError=").append(activeSource.lastError());
    }
    sb.append(']');
    return sb.toString();
  }

  private static RuntimeState state() {
    RuntimeStateSource activeSource = source;
    if (activeSource == null) {
      return null;
    }
    try {
      return activeSource.current();
    } catch (RuntimeException e) {
      // A read path that can throw would abort the user's iteration. Degrading to the
      // start-time profile is the only acceptable failure here.
      return null;
    }
  }

  private static StartupProfile startup() {
    StartupProfile profile = startup;
    return profile == null ? StartupProfile.of(VUS_UNBOUNDED, 0d) : profile;
  }

  /**
   * Static initialisers must not be able to throw: a failed one leaves the class permanently
   * unusable ({@code NoClassDefFoundError}) for the whole JVM, which would fail the user's
   * simulation rather than degrade our feature.
   */
  private static RuntimeStateSource createSource() {
    try {
      return RuntimeStateSource.fromEnvironment();
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static StartupProfile createStartupProfile() {
    try {
      return StartupProfile.fromEnvironment();
    } catch (RuntimeException e) {
      return StartupProfile.of(VUS_UNBOUNDED, 0d);
    }
  }

  private static String toUpperSnake(String key) {
    StringBuilder sb = new StringBuilder(key.length());
    for (int i = 0; i < key.length(); i++) {
      char c = key.charAt(i);
      sb.append(c == '.' || c == '-' ? '_' : Character.toUpperCase(c));
    }
    return sb.toString();
  }

  /** Test seam — package-private so only tests in this package can reach it. */
  static void useForTesting(RuntimeStateSource testSource, StartupProfile testStartup) {
    source = testSource;
    startup = testStartup;
  }

  /** Test seam — restore the production wiring. */
  static void resetForTesting() {
    source = createSource();
    startup = createStartupProfile();
  }
}
