/** Emit MiniPerfCorrelation.java for the Gatling 3.13 Java DSL. */
export function gatlingCorrelationPlugin():string {
  return String.raw`import static io.gatling.javaapi.core.CoreDsl.bodyBytes;
import io.gatling.javaapi.core.Session;
import io.gatling.http.response.Response;
import io.gatling.javaapi.http.HttpRequestActionBuilder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class MiniPerfCorrelation {
  private static final String KEY = "__miniperf_correlation";
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private static String identifier(String name) {
    if (name == null || !name.matches("[a-zA-Z_][a-zA-Z0-9_]{0,63}"))
      throw new IllegalArgumentException("Invalid correlation identifier");
    return name;
  }

  // This object belongs to one user iteration. Do not expose its contents
  // through Gatling's diagnostic rendering of the session.
  private final Map<String,String> values = new HashMap<>();

  public static Session reset(Session session) {
    return session.set(KEY,new MiniPerfCorrelation());
  }

  private static String value(Session session, String name) {
    MiniPerfCorrelation state = session.get(KEY);
    if (state == null || !state.values.containsKey(name))
      throw new IllegalStateException("Missing correlation variable");
    return state.values.get(name);
  }

  private static boolean capture(Response response, Session session, Map<String,JsonNode> paths) {
    MiniPerfCorrelation state = session.get(KEY);
    if (state == null) return false;
    state.values.keySet().removeAll(paths.keySet());
    try {
      JsonNode root = null;
      var next = new HashMap<String,String>();
      for (var entry : paths.entrySet()) {
        if (entry.getValue().isObject()) {
          var headers = response.headers().getAll(entry.getValue().get("header").textValue());
          if (headers.size() != 1) return false;
          String raw = headers.get(0);
          if (raw.isEmpty() || raw.length() > 4096 ||
              raw.chars().anyMatch(c -> c < 33 || c > 126 || c == ',')) return false;
          next.put(entry.getKey(),raw);
          continue;
        }
        if (root == null) {
          if (response.body().length() > 32768) return false;
          String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body().bytes())).toString();
          root = JSON.readTree(text);
        }
        JsonNode node = root;
        for (JsonNode part : entry.getValue()) {
          // Jackson's typed accessors never coerce a numeric index to an object key.
          node = part.isInt() ? node.get(part.intValue()) : node.get(part.textValue());
          if (node == null) return false;
        }
        if (!node.isTextual()) return false;
        String raw = node.textValue();
        if (raw.isEmpty() || raw.length() > 4096 || raw.getBytes(StandardCharsets.UTF_8).length > 4096
            || !StandardCharsets.UTF_8.newEncoder().canEncode(raw)) return false;
        next.put(entry.getKey(),raw);
      }
      state.values.putAll(next);
      return true;
    } catch (Exception malformed) {
      return false;
    }
  }

  public static HttpRequestActionBuilder bind(HttpRequestActionBuilder request, String bindings) {
    var paths = new LinkedHashMap<String,JsonNode>();
    try {
      JsonNode spec = JSON.readTree(bindings);
      if (!spec.isObject()) throw new IllegalArgumentException();
      for (var it = spec.fields(); it.hasNext();) {
        var section = it.next();
        boolean extract = section.getKey().equals("extract");
        if ((!extract && !section.getKey().equals("query")) || !section.getValue().isObject())
          throw new IllegalArgumentException();
        for (var fields = section.getValue().fields(); fields.hasNext();) {
          var field = fields.next();
          String name = identifier(field.getKey());
          JsonNode arg = field.getValue();
          if (extract && arg.isObject()) {
            JsonNode header = arg.path("header");
            if (arg.size() != 1 || !header.isTextual() ||
                !header.textValue().matches("x-(?:[a-z][a-z0-9]{0,30}-){1,3}id"))
              throw new IllegalArgumentException();
            paths.put(name,arg);
          } else if (extract) {
            if (!arg.isArray() || arg.size() < 1 || arg.size() > 16) throw new IllegalArgumentException();
            for (var part : arg) {
              if (part.isTextual()) identifier(part.textValue());
              else if (!part.isInt() || part.intValue() < 0 || part.intValue() > 65535)
                throw new IllegalArgumentException();
            }
            paths.put(name,arg);
          } else {
            String variable = identifier(arg.textValue());
            request = request.queryParam(name,s -> value(s,variable));
          }
        }
      }
    } catch (Exception invalid) {
      throw new IllegalArgumentException("Invalid correlation bindings");
    }
    if (paths.isEmpty()) return request;
    // checkIf exposes headers alongside the body. The byte check requests body
    // retention and reports a constant failure without disclosing any values.
    return request.checkIf((response,s) -> !capture(response,s,paths))
        .then(bodyBytes().transform(ignored -> false).is(true).name("miniperf authored assertion (correlation)"));
  }
}
`;
}
