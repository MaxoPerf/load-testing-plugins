package com.maxoperf.gatling;

/**
 * The load profile the simulation STARTED with — the fallback for every live value.
 *
 * <p>This class exists because of one failure mode. A load profile is usually handed to a Gatling
 * simulation as JVM system properties ({@code peakLoad}, {@code rampUp}, ...), read once at
 * construction. If the helper answered {@code 0} whenever {@code runtime.json} was missing, which
 * it is until the first live change, an opted-in simulation would admit zero users and generate no
 * load while everything reported a healthy run.
 *
 * <p>So the fallback is the start-time value, and where even that is unknown the answer is
 * "unbounded" (every injected user admitted, no pacing), which is how the simulation behaves with
 * no helper at all. Every default in this file points in that direction.
 */
final class StartupProfile {

  /**
   * The explicit declaration of the start-time VU count, as a JVM system property or an environment
   * variable. Both are read before the fallback spellings below, because they are statements rather
   * than guesses.
   */
  private static final String[] VUS_PROPERTIES = {"maxoperf.vus"};

  static final String[] VUS_ENV_VARS = {"MAXOPERF_START_VUS"};

  /**
   * Fallback spellings: {@code peakLoad} is the name Taurus uses; {@code concurrency} and
   * {@code users} are what hand-written simulations often call it.
   */
  private static final String[] VUS_FALLBACK_PROPERTIES = {"peakLoad", "concurrency", "users"};

  private static final String[] THROUGHPUT_PROPERTIES = {"maxoperf.throughput"};

  static final String[] THROUGHPUT_ENV_VARS = {"MAXOPERF_START_THROUGHPUT_RPS"};

  private static final String[] THROUGHPUT_FALLBACK_PROPERTIES = {"throughput", "targetRps"};

  private final int vus;
  private final double throughputRps;

  private StartupProfile(int vus, double throughputRps) {
    this.vus = vus;
    this.throughputRps = throughputRps;
  }

  static StartupProfile fromEnvironment() {
    return new StartupProfile(resolveVus(), resolveThroughput());
  }

  /** Package-private factory for tests. */
  static StartupProfile of(int vus, double throughputRps) {
    return new StartupProfile(vus, throughputRps);
  }

  /** The start-time VU count, or {@link MaxoPerf#VUS_UNBOUNDED} when nothing declared one. */
  int vus() {
    return vus;
  }

  /** The start-time RPS target, or {@code 0} — which means UNLIMITED, never "stopped". */
  double throughputRps() {
    return throughputRps;
  }

  /**
   * The number of users doing work at start, or {@code 0} meaning UNKNOWN.
   *
   * <p>Zero is deliberately the "unknown" answer and it is not a usable denominator — see
   * {@link MaxoPerf#paceMillis()}, which refuses to derive a pace from it. The previous value here
   * was {@code 1}, which reads as a safe non-zero default and is in fact the single worst number in
   * the range: {@code pace = 1 / rps} paces EACH user as though it were the only one, so a pool of
   * N users produces {@code N × rps} — an N-fold OVERSHOOT on a control an operator reaches for
   * precisely when they want less load. A fabricated denominator does not degrade the feature, it
   * inverts it.
   */
  int paceDenominator() {
    return vus == MaxoPerf.VUS_UNBOUNDED || vus <= 0 ? 0 : vus;
  }

  /** True when something actually DECLARED the start-time VU count. */
  boolean vusKnown() {
    return paceDenominator() > 0;
  }

  private static int resolveVus() {
    Integer declared = firstPositiveInt(VUS_PROPERTIES, VUS_ENV_VARS);
    if (declared != null) {
      return declared.intValue();
    }
    for (String key : VUS_FALLBACK_PROPERTIES) {
      Integer value = parseInt(systemProperty(key));
      if (value != null && value.intValue() > 0) {
        return value.intValue();
      }
    }
    return MaxoPerf.VUS_UNBOUNDED;
  }

  private static double resolveThroughput() {
    Double declared = firstPositiveDouble(THROUGHPUT_PROPERTIES, THROUGHPUT_ENV_VARS);
    if (declared != null) {
      return declared.doubleValue();
    }
    for (String key : THROUGHPUT_FALLBACK_PROPERTIES) {
      Double value = parseDouble(systemProperty(key));
      if (value != null && value.doubleValue() > 0) {
        return value.doubleValue();
      }
    }
    return 0d;
  }

  /** The explicit declaration: system property first, then environment. */
  private static Integer firstPositiveInt(String[] properties, String[] envVars) {
    for (String key : properties) {
      Integer value = parseInt(systemProperty(key));
      if (value != null && value.intValue() > 0) {
        return value;
      }
    }
    for (String key : envVars) {
      Integer value = parseInt(env(key));
      if (value != null && value.intValue() > 0) {
        return value;
      }
    }
    return null;
  }

  private static Double firstPositiveDouble(String[] properties, String[] envVars) {
    for (String key : properties) {
      Double value = parseDouble(systemProperty(key));
      if (value != null && value.doubleValue() > 0) {
        return value;
      }
    }
    for (String key : envVars) {
      Double value = parseDouble(env(key));
      if (value != null && value.doubleValue() > 0) {
        return value;
      }
    }
    return null;
  }

  private static Integer parseInt(String raw) {
    if (raw == null) {
      return null;
    }
    try {
      return Integer.valueOf(raw.trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Double parseDouble(String raw) {
    if (raw == null) {
      return null;
    }
    try {
      return Double.valueOf(raw.trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static String systemProperty(String key) {
    try {
      return System.getProperty(key);
    } catch (SecurityException e) {
      return null;
    }
  }

  static String env(String key) {
    try {
      return System.getenv(key);
    } catch (SecurityException e) {
      return null;
    }
  }

  @Override
  public String toString() {
    return "StartupProfile[vus="
        + (vus == MaxoPerf.VUS_UNBOUNDED ? "unbounded" : Integer.toString(vus))
        + ", throughputRps="
        + throughputRps
        + "]";
  }
}
