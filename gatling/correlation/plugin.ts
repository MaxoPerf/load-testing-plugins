/** Emit MiniPerfCorrelation.java for the Gatling 3.13 Java DSL. */
export function gatlingCorrelationPlugin():string {
  return String.raw`import static io.gatling.javaapi.core.CoreDsl.bodyBytes;
import io.gatling.javaapi.core.Session;
import io.gatling.http.response.Response;
import io.gatling.javaapi.http.HttpRequestActionBuilder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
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

  private static String header(Response response, String name) {
    var values = response.headers().getAll(name);
    if (values.size() != 1) throw new IllegalArgumentException();
    String raw = values.get(0);
    if (raw.isEmpty() || raw.length() > 4096 ||
        raw.chars().anyMatch(c -> c < 33 || c > 126 || c == ',')) throw new IllegalArgumentException();
    return raw;
  }

  private static Map<String,String> location(Response response) {
    String raw = header(response,"Location");
    int query = raw.indexOf('?');
    if (query < 0 || raw.startsWith("//") || raw.indexOf('#') >= 0 || raw.indexOf('\\') >= 0)
      throw new IllegalArgumentException();
    String path = raw.substring(0,query);
    int colon = path.indexOf(':'), slash = path.indexOf('/');
    if (colon >= 0 && (slash < 0 || colon < slash)) {
      if (!path.regionMatches(colon,"://",0,3)) throw new IllegalArgumentException();
      int end = path.indexOf('/',colon+3);
      URI target = URI.create(end < 0 ? path : path.substring(0,end));
      var source = response.request().getUri();
      String scheme = target.getScheme();
      if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) ||
          !scheme.equalsIgnoreCase(source.getScheme()) || target.getRawUserInfo() != null ||
          !source.getHost().equalsIgnoreCase(target.getHost()) ||
          (target.getPort() < 0 ? source.getSchemeDefaultPort() : target.getPort()) != source.getExplicitPort())
        throw new IllegalArgumentException();
    }
    String[] pairs = raw.substring(query+1).split("&",-1);
    if (pairs.length > 128) throw new IllegalArgumentException();
    var seen = new HashSet<String>();
    var fields = new HashMap<String,String>();
    for (String pair : pairs) {
      int eq = pair.indexOf('=');
      if (eq < 1) throw new IllegalArgumentException();
      String key = identifier(pair.substring(0,eq));
      // URLDecoder rejects malformed escapes. Its invalid UTF-8 replacement
      // character is outside the printable ASCII range and also fails closed.
      String value = URLDecoder.decode(pair.substring(eq+1),StandardCharsets.UTF_8);
      if (!seen.add(key.toLowerCase(Locale.ROOT)) || value.isEmpty() || value.length() > 4096 ||
          value.chars().anyMatch(c -> c < 32 || c > 126)) throw new IllegalArgumentException();
      fields.put(key,value);
    }
    return fields;
  }

  private static boolean capture(Response response, Session session, Map<String,JsonNode> paths) {
    MiniPerfCorrelation state = session.get(KEY);
    if (state == null) return false;
    state.values.keySet().removeAll(paths.keySet());
    try {
      JsonNode root = null;
      Map<String,String> redirect = null;
      var next = new HashMap<String,String>();
      for (var entry : paths.entrySet()) {
        if (entry.getValue().has("location")) {
          if (redirect == null) redirect = location(response);
          String field = redirect.get(entry.getValue().get("location").textValue());
          if (field == null) return false;
          next.put(entry.getKey(),field);
          continue;
        }
        if (entry.getValue().has("header")) {
          next.put(entry.getKey(),header(response,entry.getValue().get("header").textValue()));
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
            if (arg.size() != 1) throw new IllegalArgumentException();
            if (arg.has("location")) identifier(arg.get("location").textValue());
            else if (!arg.path("header").isTextual() ||
                !arg.get("header").textValue().matches("x-(?:[a-z][a-z0-9]{0,30}-){1,3}id"))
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
