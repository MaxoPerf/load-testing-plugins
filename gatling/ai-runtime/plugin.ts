/** Emit MiniPerfRuntime.java for the Gatling 3.13 Java DSL. */
export function gatlingRuntimePlugin(stepIds:readonly string[],timeoutMs:number,
    /** act, type and read steps. Every other step is an assertion. Reads need MiniPerfCorrelation. */
    actions:Record<string,{action:'act'|'type'|'read';save?:string}>={}):string {
  if(!Array.isArray(stepIds)||!stepIds.length||new Set(stepIds).size!==stepIds.length||
     Array.from(stepIds).some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct Gatling runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid Gatling runtime timeout');
  const entries=Object.entries(actions).map(([id,{action,save}])=>[id,action,save??''].join(':'));
  const reads=Object.values(actions).some(({action})=>action==='read');
  const literal=(text:string)=>'String.join("", '+(text.match(/.{1,16000}/g)??['']).map(part=>JSON.stringify(part)).join(', ')+')';
  return String.raw`import static io.gatling.javaapi.core.CoreDsl.*;
import io.gatling.javaapi.core.ActionBuilder;
import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.http.HttpRequestActionBuilder;
import io.gatling.http.response.Response;
import io.gatling.core.action.Action;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.typesafe.scalalogging.Logger;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

public final class MiniPerfRuntime {
  private static final Set<String> STEPS = Set.of(String.join("", ${stepIds.join(',').match(/.{1,16000}/g)!.map(part=>JSON.stringify(part)).join(', ')}).split(","));
  private static final int TIMEOUT = ${timeoutMs};
  private static final String TOKEN = System.getenv("MINIPERF_RUNTIME_TOKEN");
  private static final String PORT = System.getenv("MINIPERF_RUNTIME_PORT");
  private static final String KEY = "__miniperf_runtime";
  private static final String ERROR = "MiniPerf runtime evaluation failed";
  private static final boolean V2 = useV2();
  private static final String ATTEMPT = "X-MiniPerf-Attempt";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient CLIENT = HttpClient.newBuilder()
      .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
      .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofMillis(TIMEOUT)).build();
  private static final Pattern SENSITIVE = Pattern.compile(
      "(?i)password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|^pwd$");
  private static final Pattern VERDICT = Pattern.compile(
      "\\s*\\{\\s*\"outcome\"\\s*:\\s*\"(pass|fail)\"\\s*\\}\\s*");

  private static final ObjectMapper STRICT = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
  // id:action:save for each act, type and read step.
  private static final Map<String,String[]> ACTIONS = new HashMap<>();
  static {
    for (String entry : ${literal(entries.join(','))}.split(",")) {
      String[] parts = entry.split(":",3);
      if (parts.length == 3) ACTIONS.put(parts[0],parts);
    }
  }

  private static final class Result {
    final String error;
    final JsonNode answer;
    Result(String error, JsonNode answer) { this.error = error; this.answer = answer; }
  }

  private static String origin(String scheme, String host, int port) {
    return (scheme + "://" + host).toLowerCase(Locale.ROOT) + ":" +
        (port > 0 ? port : scheme.equalsIgnoreCase("https") ? 443 : 80);
  }

  // act, type and read accept only their own kind of answer.
  private static JsonNode answer(byte[] body, boolean read) {
    try {
      JsonNode answer = STRICT.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
      var names = new ArrayList<String>();
      answer.fieldNames().forEachRemaining(names::add);
      require(answer.isObject() && names.equals(read ? List.of("outcome","value") : List.of("outcome","method","url")));
      for (String name : names) require(answer.get(name).isTextual());
      require(answer.get("outcome").textValue().equals(read ? "value" : "request"));
      return answer;
    } catch (java.io.IOException invalid) {
      throw new IllegalArgumentException(ERROR);
    }
  }

  private static Session apply(Session session, String[] step, JsonNode answer, String source) {
    if (step[1].equals("read")) {
      String value = answer.get("value").textValue();
      require(!value.isEmpty() && StandardCharsets.UTF_8.newEncoder().canEncode(value)
          && value.getBytes(StandardCharsets.UTF_8).length <= 4096);
      ${reads?'return MiniPerfCorrelation.store(session,step[2],value);':'throw new IllegalStateException(ERROR);'}
    }
    String url = answer.get("url").textValue();
    URI target = URI.create(url);
    boolean same = source.equals(origin(target.getScheme(),target.getHost(),target.getPort()));
    return session.set("__miniperf_next",answer.get("method").textValue() + (same ? " 1" : " 0"))
        .set("__miniperf_url",url);
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException(ERROR);
  }

  private static boolean useV2() {
    String version = System.getenv("MINIPERF_RUNTIME_PROTOCOL");
    require(version == null || version.equals("1") || version.equals("2"));
    return "2".equals(version);
  }

  private static String nextAttempt() {
    byte[] bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    return String.format(Locale.ROOT,"%032x",new BigInteger(1,bytes));
  }

  private static void collect(Set<String> secrets, io.netty.handler.codec.http.HttpHeaders headers) {
    for (var entry : headers) {
      String name = entry.getKey(), value = entry.getValue();
      if (!SENSITIVE.matcher(name).find()) continue;
      secrets.add(value.replaceFirst("(?i)^(bearer|basic)\\s+", ""));
      if (name.equalsIgnoreCase("cookie") || name.equalsIgnoreCase("set-cookie")) {
        for (String part : value.split(";")) {
          int i = part.indexOf('=');
          if (i >= 0) secrets.add(part.substring(i+1).trim().replaceAll("^\"|\"$", ""));
          if (name.equalsIgnoreCase("set-cookie")) break;
        }
      }
    }
  }

  private static void inspect(String value, Set<String> secrets) {
    for (String secret : secrets) require(secret.isEmpty() || !value.contains(secret));
  }

  private static Map<String,Object> evidence(Response response, Session session, String counter) throws Exception {
    int status = response.status().code();
    require(status >= 100 && status <= 599 && response.body().length() <= 32768);
    var media = response.headers().getAll("Content-Type");
    require(media.size() <= 1);
    if (!media.isEmpty()) {
      String type = media.get(0).split(";",2)[0].trim().toLowerCase(Locale.ROOT);
      require(type.equals("application/json") || type.equals("text/plain") ||
          type.matches("application/[a-z0-9._+-]+\\+json"));
    }
    String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body().bytes())).toString();
    var secrets = new HashSet<String>();
    secrets.add(TOKEN);
    collect(secrets, response.headers());
    collect(secrets, response.request().getHeaders());
    for (var cookie : response.request().getCookies()) secrets.add(cookie.value());
    inspect(body, secrets);
    if (body.contains("\\") && body.stripLeading().matches("(?s)[\\[{\"].*")) {
      try (var parser = JSON.getFactory().createParser(body)) {
        for (JsonToken token; (token = parser.nextToken()) != null;)
          if (token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING) inspect(parser.getText(), secrets);
      }
    }
    int iteration = session.getInt(counter);
    // A generated simulation numbers its load users, apart from other scenarios.
    long vu = session.contains("__miniperf_user") ? session.getLong("__miniperf_user") : session.userId();
    require(iteration >= 0 && vu > 0 && session.scenario().length() <= 128 &&
        !session.scenario().isEmpty() && session.scenario().chars().noneMatch(Character::isISOControl));
    return Map.of("vu",vu, "iteration",iteration, "scenario",session.scenario(),
        "status",status, "body",body);
  }

  private static final class Reply implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> bytes = HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private int remaining;
    Reply(int limit) { remaining = limit; }
    public CompletionStage<byte[]> getBody() { return bytes.getBody(); }
    public void onSubscribe(Flow.Subscription sub) { subscription = sub; bytes.onSubscribe(sub); }
    public void onNext(List<ByteBuffer> buffers) {
      for (ByteBuffer b : buffers) {
        if ((remaining -= b.remaining()) < 0) {
          subscription.cancel();
          bytes.onError(new IllegalArgumentException(ERROR));
          return;
        }
      }
      bytes.onNext(buffers);
    }
    public void onError(Throwable error) { bytes.onError(error); }
    public void onComplete() { bytes.onComplete(); }
  }

  // Never run bridge traffic through Gatling's HTTP engine or block a VU event loop.
  private static CompletableFuture<Result> decide(byte[] data, String[] action) {
    String path = V2 ? "/v2/evaluate" : "/evaluate";
    var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+PORT+path))
        .header("Content-Type","application/json").header("Authorization","Bearer "+TOKEN);
    String attempt = V2 ? nextAttempt() : null;
    if (V2) builder.header(ATTEMPT,attempt);
    var request = builder.timeout(Duration.ofMillis(TIMEOUT))
        .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
    var pending = CLIENT.sendAsync(request, info -> new Reply(action == null ? 1024 : 16384));
    return pending.thenApply(reply -> {
      if (reply.statusCode() == 504) return new Result("MiniPerf runtime bridge timed out",null);
      require(reply.statusCode() == 200);
      if (V2) require(reply.headers().allValues(ATTEMPT).equals(List.of(attempt)));
      if (action != null) return new Result("",answer(reply.body(),action[1].equals("read")));
      var match = VERDICT.matcher(new String(reply.body(), StandardCharsets.UTF_8));
      require(match.matches());
      return new Result(match.group(1).equals("pass") ? "" : "MiniPerf runtime assertion failed",null);
    }).orTimeout(TIMEOUT, TimeUnit.MILLISECONDS).exceptionally(error -> {
      pending.cancel(true);
      return new Result(error instanceof TimeoutException || error.getCause() instanceof HttpTimeoutException
          ? "MiniPerf runtime bridge timed out" : ERROR,null);
    });
  }

  private static final class Observation { Map<String,Object> data; String origin; }

  // Reuse a single response, serializing one observation at a time in source order.
  private static CompletableFuture<Result> checkStep(Observation slot, String step) {
    try {
      var input = new HashMap<>(slot.data);
      input.put("stepId",step);
      byte[] data = JSON.writeValueAsBytes(input);
      require(data.length <= 131072);
      return decide(data,ACTIONS.get(step));
    } catch (Exception invalid) {
      return CompletableFuture.completedFuture(new Result(ERROR,null));
    }
  }

  public static ChainBuilder evaluate(String step, String counter, HttpRequestActionBuilder request) {
    return evaluate(List.of(step),counter,request);
  }

  public static ChainBuilder evaluate(List<String> ids, String counter, HttpRequestActionBuilder request) {
    List<String> steps = List.copyOf(ids);
    require(System.getProperty("jdk.httpclient.HttpClient.log","").isEmpty()
        && !Boolean.getBoolean("jdk.internal.httpclient.debug")
        && !steps.isEmpty() && STEPS.containsAll(steps) && new HashSet<>(steps).size() == steps.size()
        && TOKEN != null && TOKEN.matches("[A-Za-z0-9_-]{32,128}")
        && PORT != null && PORT.matches("[1-9][0-9]{0,4}") && Integer.parseInt(PORT) <= 65535
        && counter != null && !counter.isEmpty() && !counter.equals(KEY));
    // Per-session slot, never a shared last-response cache. The body check asks
    // Gatling to retain this request's bytes even when no other check needs them.
    var captured = request.checkIf((response,session) -> {
      Observation slot = session.get(KEY);
      try {
        slot.data = evidence(response,session,counter);
        var uri = response.request().getUri();
        slot.origin = origin(uri.getScheme(),uri.getHost(),uri.getExplicitPort());
      }
      catch (Exception unsafe) { slot.data = null; }
      return true;
    }).then(bodyBytes().exists());
    ActionBuilder bridge = () -> (context,next) -> new Action() {
      public String name() { return "MiniPerf runtime " + steps.get(0); }
      public Logger logger() { return next.logger(); }
      public void com$typesafe$scalalogging$StrictLogging$_setter_$logger_$eq(Logger unused) {}
      public void execute(io.gatling.core.session.Session raw) {
        Session session = new Session(raw);
        Observation slot = session.get(KEY);
        Session clean = session.remove(KEY);
        // Native status checks complete after capture. A failed HTTP request
        // keeps its native KO and must not consume any bridge budget.
        if (session.isFailed()) {
          next.$bang(clean.set(KEY,"").asScala());
          return;
        }
        try {
          require(slot != null && slot.data != null);
          CompletableFuture<Result> pending = CompletableFuture.completedFuture(new Result("",null));
          var answers = new LinkedHashMap<String,JsonNode>();
          for (String step : steps) {
            pending = pending.thenCompose(previous -> !previous.error.isEmpty()
                ? CompletableFuture.completedFuture(previous) : checkStep(slot,step).thenApply(result -> {
                  if (result.answer != null) answers.put(step,result.answer);
                  return result;
                }));
          }
          pending.thenAccept(result -> {
            String message = result.error;
            Session updated = clean;
            try {
              if (message.isEmpty())
                for (var entry : answers.entrySet())
                  updated = apply(updated,ACTIONS.get(entry.getKey()),entry.getValue(),slot.origin);
            } catch (Exception invalid) {
              message = ERROR;
            }
            next.$bang(updated.set(KEY,message).asScala());
          });
        } catch (Exception invalid) {
          next.$bang(clean.set(KEY,ERROR).asScala());
        }
      }
    };
    return exec(session -> session.set(KEY,new Observation()))
        .exec(captured).exec(bridge)
        .exec(crashLoadGeneratorIf(s -> s.getString(KEY), s -> !"".equals(s.getString(KEY))))
        .exec(s -> s.remove(KEY));
  }
}
`;
}
