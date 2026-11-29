package com.maxoperf.gatling;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One parsed {@code runtime.json} document: the desired state last written.
 *
 * <p>{@code revision} is the first key by design, and every field is optional from this side: a
 * newer writer may add keys this jar has never heard of (ignored), and an older one may omit keys
 * this jar reads (treated as "not set", which resolves to the start-time value in
 * {@link MaxoPerf}, never to zero).
 */
final class RuntimeState {

  /** Highest revision this process has read or written; the HTTP endpoint continues from it. */
  static final AtomicLong HIGH_WATER = new AtomicLong();

  /** Largest integer a JSON number holds exactly; a larger "revision" is not one. */
  static final long MAX_REVISION = 1L << 53;

  private final long revision;
  private final Map<String, String> properties;
  private final Integer virtualUsers;
  private final Double throughputRps;
  private final boolean paused;

  private RuntimeState(
      long revision,
      Map<String, String> properties,
      Integer virtualUsers,
      Double throughputRps,
      boolean paused) {
    this.revision = revision;
    this.properties = properties;
    this.virtualUsers = virtualUsers;
    this.throughputRps = throughputRps;
    this.paused = paused;
  }

  long revision() {
    return revision;
  }

  Map<String, String> properties() {
    return properties;
  }

  /** {@code null} when the document carries no VU target — NOT zero. */
  Integer virtualUsers() {
    return virtualUsers;
  }

  /** {@code null} when the document carries no RPS target — NOT zero (zero means "unlimited"). */
  Double throughputRps() {
    return throughputRps;
  }

  boolean paused() {
    return paused;
  }

  /**
   * Parse a document, or return {@code null} when it is unusable.
   *
   * <p>Null rather than an exception because the caller's correct response is identical for every
   * failure mode (absent file, torn read, garbage): keep the previous state. The writer renames the
   * file into place atomically so a torn read should be impossible — "should be" is why this returns
   * null instead of trusting it.
   */
  static RuntimeState parse(String text) {
    Object root;
    try {
      root = Json.parse(text);
    } catch (Json.JsonException e) {
      return null;
    }
    if (!(root instanceof Map)) {
      return null;
    }
    Map<?, ?> doc = (Map<?, ?>) root;
    long revision = longValue(doc.get("revision"), 0L);
    HIGH_WATER.accumulateAndGet(revision, Math::max);
    return new RuntimeState(
        revision,
        stringMap(doc.get("properties")),
        intOrNull(doc.get("virtualUsers")),
        doubleOrNull(doc.get("throughputRps")),
        Boolean.TRUE.equals(doc.get("paused")));
  }

  private static long longValue(Object value, long fallback) {
    if (value instanceof Number && Math.abs(((Number) value).doubleValue()) <= MAX_REVISION) {
      return ((Number) value).longValue();
    }
    return fallback;
  }

  private static Integer intOrNull(Object value) {
    if (value instanceof Number) {
      return Integer.valueOf((int) Math.round(((Number) value).doubleValue()));
    }
    return null;
  }

  private static Double doubleOrNull(Object value) {
    if (value instanceof Number) {
      return Double.valueOf(((Number) value).doubleValue());
    }
    return null;
  }

  private static Map<String, String> stringMap(Object value) {
    if (!(value instanceof Map)) {
      return Collections.emptyMap();
    }
    Map<String, String> out = new LinkedHashMap<String, String>();
    for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
      Object key = entry.getKey();
      Object raw = entry.getValue();
      if (!(key instanceof String) || raw == null) {
        continue;
      }
      out.put((String) key, scalarToString(raw));
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * Properties are strings on the wire, but a hand-written or future document may carry a number or
   * a boolean. Rendering it rather than dropping it means a value that was
   * set never comes back absent because of its JSON type.
   */
  private static String scalarToString(Object value) {
    if (value instanceof String) {
      return (String) value;
    }
    if (value instanceof Double) {
      double d = ((Double) value).doubleValue();
      if (d == Math.rint(d) && !Double.isInfinite(d)) {
        return Long.toString((long) d);
      }
      return Double.toString(d);
    }
    if (value instanceof List || value instanceof Map) {
      return String.valueOf(value);
    }
    return String.valueOf(value);
  }

  @Override
  public String toString() {
    return "RuntimeState[revision="
        + revision
        + ", virtualUsers="
        + virtualUsers
        + ", throughputRps="
        + throughputRps
        + ", paused="
        + paused
        + ", properties="
        + properties.size()
        + "]";
  }
}
