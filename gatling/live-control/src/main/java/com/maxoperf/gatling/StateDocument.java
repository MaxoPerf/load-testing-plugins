package com.maxoperf.gatling;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The writable view of {@code runtime.json}, used by the HTTP endpoint only. The simulation never
 * sees it: it reads the file through {@link RuntimeStateSource} like any other writer's.
 */
final class StateDocument {

  static final int MAX_VIRTUAL_USERS = 1_000_000;
  static final int MAX_PROPERTIES = 100;

  /** A PATCH body the endpoint refuses; the message is returned to the client. */
  static final class InvalidPatch extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidPatch(String message) {
      super(message);
    }
  }

  /** Always holds the contract keys in file order, followed by any unknown keys found on disk. */
  private final Map<String, Object> doc;

  private StateDocument(Map<String, Object> doc) {
    this.doc = doc;
  }

  /**
   * The document on disk, normalized: every contract field is present, and one of a wrong type or out
   * of range reads as its default. Unknown keys are kept. A missing or malformed file is the empty
   * document.
   */
  static StateDocument read(Path directory) {
    Map<String, Object> doc = new LinkedHashMap<String, Object>();
    doc.put("revision", 0L);
    doc.put("updatedAtUnixMs", null);
    doc.put("properties", new LinkedHashMap<String, Object>());
    doc.put("virtualUsers", null);
    doc.put("throughputRps", null);
    doc.put("paused", false);
    doc.put("files", new ArrayList<Object>());
    try {
      String text =
          new String(
              Files.readAllBytes(directory.resolve(RuntimeStateSource.RUNTIME_STATE_FILENAME)),
              StandardCharsets.UTF_8);
      RuntimeState state = RuntimeState.parse(text); // also records the revision as seen
      if (state == null) {
        return new StateDocument(doc);
      }
      Map<?, ?> raw = (Map<?, ?>) Json.parse(text);
      for (Map.Entry<?, ?> entry : raw.entrySet()) {
        if (!doc.containsKey(entry.getKey())) {
          doc.put((String) entry.getKey(), entry.getValue());
        }
      }
      Long revision = count(raw.get("revision"), RuntimeState.MAX_REVISION);
      doc.put("revision", revision == null ? 0L : revision);
      doc.put("updatedAtUnixMs", count(raw.get("updatedAtUnixMs"), RuntimeState.MAX_REVISION));
      Object properties = raw.get("properties");
      if (properties instanceof Map) {
        Map<Object, Object> strings = new LinkedHashMap<Object, Object>((Map<?, ?>) properties);
        strings.values().removeIf(value -> !(value instanceof String));
        doc.put("properties", strings);
      }
      doc.put("virtualUsers", count(raw.get("virtualUsers"), MAX_VIRTUAL_USERS));
      Object rps = raw.get("throughputRps");
      if (rps instanceof Double && (Double) rps >= 0 && !Double.isInfinite((Double) rps)) {
        doc.put("throughputRps", rps);
      }
      doc.put("paused", state.paused());
      Object files = raw.get("files");
      if (files instanceof List) {
        List<Object> names = new ArrayList<Object>((List<?>) files);
        names.removeIf(name -> !(name instanceof String));
        doc.put("files", names);
      }
    } catch (IOException | RuntimeException e) {
      // Missing or unreadable: change nothing, i.e. the empty document.
    }
    return new StateDocument(doc);
  }

  /** {@code value} as a whole number from 0 to {@code max}, else {@code null}. */
  private static Long count(Object value, long max) {
    if (value instanceof Double) {
      double d = (Double) value;
      if (d >= 0 && d <= max && d == Math.rint(d)) {
        return (long) d;
      }
    }
    return null;
  }

  long revision() {
    return (Long) doc.get("revision");
  }

  /**
   * Validate a parsed PATCH body and apply it, bumping {@code revision} past everything this process
   * has seen. Nothing is changed when validation fails.
   */
  void merge(Object patch) {
    if (!(patch instanceof Map)) {
      throw new InvalidPatch("body must be a JSON object");
    }
    Map<String, Object> next = new LinkedHashMap<String, Object>(doc);
    for (Map.Entry<?, ?> entry : ((Map<?, ?>) patch).entrySet()) {
      String key = (String) entry.getKey();
      Object value = entry.getValue();
      switch (key) {
        case "virtualUsers":
          next.put(key, virtualUsers(value));
          break;
        case "throughputRps":
          next.put(key, throughputRps(value));
          break;
        case "paused":
          if (!(value instanceof Boolean)) {
            throw new InvalidPatch("paused must be a boolean");
          }
          next.put(key, value);
          break;
        case "properties":
          next.put(key, properties(value));
          break;
        default:
          throw new InvalidPatch("unknown key: " + key);
      }
    }
    next.put("revision", Math.max(revision(), RuntimeState.HIGH_WATER.get()) + 1);
    next.put("updatedAtUnixMs", System.currentTimeMillis());
    doc.putAll(next);
  }

  private static Object virtualUsers(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Double) {
      double d = (Double) value;
      if (d >= 0 && d <= MAX_VIRTUAL_USERS && d == Math.rint(d)) {
        return (int) d;
      }
    }
    throw new InvalidPatch(
        "virtualUsers must be an integer from 0 to " + MAX_VIRTUAL_USERS + " or null");
  }

  private static Object throughputRps(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Double) {
      double d = (Double) value;
      if (d >= 0 && !Double.isInfinite(d)) {
        return d;
      }
    }
    throw new InvalidPatch("throughputRps must be a number >= 0 or null");
  }

  private Map<String, Object> properties(Object patch) {
    if (!(patch instanceof Map)) {
      throw new InvalidPatch("properties must be an object");
    }
    Map<String, Object> merged = new LinkedHashMap<String, Object>();
    for (Map.Entry<?, ?> entry : ((Map<?, ?>) doc.get("properties")).entrySet()) {
      merged.put((String) entry.getKey(), entry.getValue());
    }
    for (Map.Entry<?, ?> entry : ((Map<?, ?>) patch).entrySet()) {
      Object value = entry.getValue();
      if (value == null) {
        merged.remove(entry.getKey());
      } else if (value instanceof String) {
        merged.put((String) entry.getKey(), value);
      } else {
        throw new InvalidPatch("property values must be strings or null");
      }
    }
    if (merged.size() > MAX_PROPERTIES) {
      throw new InvalidPatch("at most " + MAX_PROPERTIES + " properties");
    }
    return merged;
  }

  String toJson() {
    StringBuilder out = new StringBuilder();
    write(out, doc);
    return out.toString();
  }

  /** Temp file in the same directory, fsync, atomic rename: a reader never sees half a document. */
  void writeAtomically(Path directory) throws IOException {
    Path temp = directory.resolve(".runtime-" + UUID.randomUUID() + ".tmp");
    try {
      try (FileChannel channel =
          FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer bytes = ByteBuffer.wrap(toJson().getBytes(StandardCharsets.UTF_8));
        while (bytes.hasRemaining()) {
          channel.write(bytes);
        }
        channel.force(true);
      }
      Files.move(
          temp,
          directory.resolve(RuntimeStateSource.RUNTIME_STATE_FILENAME),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
    RuntimeState.HIGH_WATER.accumulateAndGet(revision(), Math::max);
  }

  /** JSON writer for what {@link Json} produces plus the integral types set above. */
  static void write(StringBuilder out, Object value) {
    if (value instanceof Map) {
      out.append('{');
      String separator = "";
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
        out.append(separator);
        string(out, (String) entry.getKey());
        out.append(':');
        write(out, entry.getValue());
        separator = ",";
      }
      out.append('}');
    } else if (value instanceof List) {
      out.append('[');
      String separator = "";
      for (Object item : (List<?>) value) {
        out.append(separator);
        write(out, item);
        separator = ",";
      }
      out.append(']');
    } else if (value instanceof String) {
      string(out, (String) value);
    } else if (value instanceof Double) {
      double d = (Double) value;
      if (Double.isNaN(d) || Double.isInfinite(d)) {
        out.append("null");
      } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
        out.append((long) d);
      } else {
        out.append(d);
      }
    } else {
      out.append(value); // Integer, Long, Boolean, null
    }
  }

  private static void string(StringBuilder out, String value) {
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '"' || c == '\\') {
        out.append('\\').append(c);
      } else if (c < 0x20 || Character.isSurrogate(c)) {
        // Surrogates are escaped so a lone one survives the UTF-8 round trip.
        out.append(String.format("\\u%04x", (int) c));
      } else {
        out.append(c);
      }
    }
    out.append('"');
  }
}
