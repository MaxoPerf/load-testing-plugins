package com.maxoperf.gatling;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A dependency-free JSON reader for {@code runtime.json} and the endpoint's request bodies.
 *
 * <p>This jar sits on the user's classpath next to their own dependencies, so it brings none: a
 * JSON library could collide with a version the simulation already pins, and a Scala dependency
 * would tie the jar to one Scala binary version.
 *
 * <p>Scope is deliberately the whole JSON grammar rather than the fields needed today: a scanner
 * that only understands the current shape breaks silently the first time a writer adds a nested
 * object, and the symptom would be a helper that reads stale numbers forever.
 */
final class Json {

  /** Thrown for malformed input. Callers treat it as "keep the last good state", never as fatal. */
  static final class JsonException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    JsonException(String message) {
      super(message);
    }
  }

  /**
   * Nesting cap.
   *
   * <p>{@code runtime.json} is two levels deep, so anything remotely near this is not our document.
   * Without the cap, {@code [[[[…} } recurses once per bracket and dies with a
   * {@link StackOverflowError} — which is an {@code Error}, not an {@code Exception}, so it sails
   * straight past every {@code catch (Exception)} on the read path in {@link RuntimeStateSource} and
   * {@link MaxoPerf} and aborts the user's iteration inside their own simulation. A depth limit
   * turns that into the {@link JsonException} those handlers already treat as "keep the last good
   * state".
   */
  static final int MAX_DEPTH = 64;

  /** The JSON number grammar: {@code Double.valueOf} alone also takes "+5", "05", "5." and ".5". */
  private static final Pattern NUMBER =
      Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

  private final String src;
  private int pos;
  private int depth;

  private Json(String src) {
    this.src = src;
  }

  /** Parse a whole document. Returns Map / List / String / Double / Boolean / null. */
  static Object parse(String text) {
    if (text == null) {
      throw new JsonException("null document");
    }
    Json parser = new Json(text);
    parser.skipWhitespace();
    Object value = parser.readValue();
    parser.skipWhitespace();
    if (parser.pos != parser.src.length()) {
      throw new JsonException("trailing content at offset " + parser.pos);
    }
    return value;
  }

  private Object readValue() {
    if (pos >= src.length()) {
      throw new JsonException("unexpected end of document");
    }
    char c = src.charAt(pos);
    switch (c) {
      case '{':
        return readNested(true);
      case '[':
        return readNested(false);
      case '"':
        return readString();
      case 't':
        return readKeyword("true", Boolean.TRUE);
      case 'f':
        return readKeyword("false", Boolean.FALSE);
      case 'n':
        return readKeyword("null", null);
      default:
        return readNumber();
    }
  }

  /** The only two recursive productions, funnelled through one depth counter. */
  private Object readNested(boolean object) {
    if (depth >= MAX_DEPTH) {
      throw new JsonException("document nests deeper than " + MAX_DEPTH + " levels");
    }
    depth++;
    try {
      return object ? readObject() : readArray();
    } finally {
      depth--;
    }
  }

  private Map<String, Object> readObject() {
    expect('{');
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    skipWhitespace();
    if (peek() == '}') {
      pos++;
      return out;
    }
    while (true) {
      skipWhitespace();
      String key = readString();
      skipWhitespace();
      expect(':');
      skipWhitespace();
      out.put(key, readValue());
      skipWhitespace();
      char c = peek();
      pos++;
      if (c == '}') {
        return out;
      }
      if (c != ',') {
        throw new JsonException("expected ',' or '}' at offset " + (pos - 1));
      }
    }
  }

  private List<Object> readArray() {
    expect('[');
    List<Object> out = new ArrayList<Object>();
    skipWhitespace();
    if (peek() == ']') {
      pos++;
      return out;
    }
    while (true) {
      skipWhitespace();
      out.add(readValue());
      skipWhitespace();
      char c = peek();
      pos++;
      if (c == ']') {
        return out;
      }
      if (c != ',') {
        throw new JsonException("expected ',' or ']' at offset " + (pos - 1));
      }
    }
  }

  private String readString() {
    expect('"');
    StringBuilder sb = new StringBuilder();
    while (true) {
      if (pos >= src.length()) {
        throw new JsonException("unterminated string");
      }
      char c = src.charAt(pos++);
      if (c == '"') {
        return sb.toString();
      }
      if (c < 0x20) {
        throw new JsonException("control character in string at offset " + (pos - 1));
      }
      if (c != '\\') {
        sb.append(c);
        continue;
      }
      if (pos >= src.length()) {
        throw new JsonException("unterminated escape");
      }
      char esc = src.charAt(pos++);
      switch (esc) {
        case '"':
          sb.append('"');
          break;
        case '\\':
          sb.append('\\');
          break;
        case '/':
          sb.append('/');
          break;
        case 'b':
          sb.append('\b');
          break;
        case 'f':
          sb.append('\f');
          break;
        case 'n':
          sb.append('\n');
          break;
        case 'r':
          sb.append('\r');
          break;
        case 't':
          sb.append('\t');
          break;
        case 'u':
          if (pos + 4 > src.length()) {
            throw new JsonException("truncated \\u escape");
          }
          int code = 0;
          for (int i = 0; i < 4; i++) {
            int digit = Character.digit(src.charAt(pos++), 16);
            if (digit < 0) {
              throw new JsonException("bad \\u escape at offset " + (pos - 1));
            }
            code = code * 16 + digit;
          }
          sb.append((char) code);
          break;
        default:
          throw new JsonException("unsupported escape \\" + esc);
      }
    }
  }

  private Double readNumber() {
    int start = pos;
    if (peek() == '-' || peek() == '+') {
      pos++;
    }
    while (pos < src.length()) {
      char c = src.charAt(pos);
      if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '-' || c == '+') {
        pos++;
      } else {
        break;
      }
    }
    String text = src.substring(start, pos);
    if (!NUMBER.matcher(text).matches()) {
      throw new JsonException("bad number at offset " + start);
    }
    return Double.valueOf(text);
  }

  private Object readKeyword(String keyword, Object value) {
    if (!src.startsWith(keyword, pos)) {
      throw new JsonException("expected '" + keyword + "' at offset " + pos);
    }
    pos += keyword.length();
    return value;
  }

  private char peek() {
    if (pos >= src.length()) {
      throw new JsonException("unexpected end of document");
    }
    return src.charAt(pos);
  }

  private void expect(char expected) {
    if (peek() != expected) {
      throw new JsonException("expected '" + expected + "' at offset " + pos);
    }
    pos++;
  }

  private void skipWhitespace() {
    while (pos < src.length()) {
      char c = src.charAt(pos);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        pos++;
      } else {
        return;
      }
    }
  }
}
