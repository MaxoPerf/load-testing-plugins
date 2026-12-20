/** Emit MiniPerfRuntime.java for the Gatling 3.13 Java DSL. */
export function gatlingRuntimePlugin(stepIds:readonly string[],timeoutMs:number,
    /** act, type and read steps. Every other step is an assertion. Reads need MiniPerfCorrelation. */
    actions:Record<string,{action:'act'|'type'|'read';save?:string}>={},controls=false,requests=false):string {
  if(!Array.isArray(stepIds)||(!stepIds.length&&controls!==true&&requests!==true)||new Set(stepIds).size!==stepIds.length||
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
  private static final Set<String> STEPS = Set.of(${stepIds.length?literal(stepIds.join(','))+'.split(",")':''});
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
      "(?i)password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|email|phone"
      + "|(?:^|[-_ ])(?:auth|pwd|key|csrf|xsrf|jwt)(?:$|[-_ ])");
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
    ${controls||requests?'require("'+(controls?'3':'2')+'".equals(version));\n    return true;':`require(version == null || version.equals("1") || version.equals("2"));
    return "2".equals(version);`}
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
    // A HEAD reply describes the resource a GET would return. Its type is not evidence.
    boolean head = response.body().length() == 0 && "HEAD".equals(String.valueOf(response.request().getMethod()));
    var media = response.headers().getAll("Content-Type");
    require(media.size() <= 1);
    if (!media.isEmpty()${controls ? ' && !head' : ''}) {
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
  private static CompletableFuture<Result> decide(byte[] data, String[] action${requests?', boolean authorize':''}) {
    String path = ${requests?'authorize ? "/v2/authorize" : ':''}V2 ? "/v2/evaluate" : "/evaluate";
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
      if (V2) require(reply.headers().allValues(ATTEMPT).equals(List.of(attempt)));${requests?String.raw`
      if (authorize) {
        try {
          var body = STRICT.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString());
          require(body.isObject() && body.size() == 1 && "authorized".equals(body.path("outcome").textValue()));
          return new Result("",null);
        } catch (java.io.IOException invalid) { throw new IllegalArgumentException(ERROR); }
      }`:''}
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
      return decide(data,ACTIONS.get(step)${requests?',false':''});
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
        .exec(${controls?'timed(captured)':'captured'}).exec(bridge)
        .exec(crashLoadGeneratorIf(s -> s.getString(KEY), s -> !"".equals(s.getString(KEY))))
        .exec(s -> s.remove(KEY));
  }${controls?controlSource:''}${requests?requestSource:''}
}
`;
}

const requestSource=String.raw`

  // One decision for this VU and iteration. Never cache or apply a returned URL.
  public static ChainBuilder authorize(String step, String method, String url, int status) {
    require(System.getProperty("jdk.httpclient.HttpClient.log","").isEmpty()
        && !Boolean.getBoolean("jdk.internal.httpclient.debug")
        && TOKEN != null && TOKEN.matches("[A-Za-z0-9_-]{32,128}")
        && PORT != null && PORT.matches("[1-9][0-9]{0,4}") && Integer.parseInt(PORT) <= 65535);
    ActionBuilder bridge = () -> (context,next) -> new Action() {
      public String name() { return "MiniPerf authorize " + step; }
      public Logger logger() { return next.logger(); }
      public void com$typesafe$scalalogging$StrictLogging$_setter_$logger_$eq(Logger unused) {}
      public void execute(io.gatling.core.session.Session raw) {
        Session s = new Session(raw);
        try {
          require(!s.isFailed());
          var frame = Map.of("stepId",step,"scenario",s.scenario(),"vu",s.getLong("__miniperf_user"),
              "iteration",s.getInt("iteration"),"method",method,"url",url,"status",status,"followRedirects",false);
          decide(JSON.writeValueAsBytes(frame),null,true).thenAccept(result ->
              next.$bang(s.set(KEY,result.error).asScala()));
        } catch (Exception invalid) {
          next.$bang(s.set(KEY,ERROR).asScala());
        }
      }
    };
    return exec(bridge)
        .exec(crashLoadGeneratorIf(s -> s.getString(KEY), s -> !"".equals(s.getString(KEY))))
        .exec(s -> s.remove(KEY));
  }`;

const controlSource=String.raw`

  private static final String STATE = "__miniperf_control";
  private static final class Visit {
    final String id = nextAttempt();
    long deadline;
    int attempt, bodies;
    boolean atLimit;
    String observation;
    String kind = "", slots = "";
    JsonNode value;
  }
  private static final class CapturedEvidence {
    final Map<String,Object> data;
    final boolean redacted;
    CapturedEvidence(Map<String,Object> data, boolean redacted) {
      this.data = data;
      this.redacted = redacted;
    }
  }
  private static final class State {
    final Deque<Visit> stack = new ArrayDeque<>();
    final Map<String,JsonNode> saved = new HashMap<>();
    CapturedEvidence evidence;
    long deadline() { return stack.isEmpty() ? Long.MAX_VALUE : stack.getLast().deadline; }
  }
  private static State state(Session s) { return s.get(STATE); }
  private static Visit current(Session s) { return state(s).stack.getLast(); }
  private static long now() { return System.nanoTime()/1000000; }
  private static final java.io.File STOP = new java.io.File("miniperf.stop");

  public static ChainBuilder guard() {
    return exec(s -> !STOP.exists() && now() < state(s).deadline() ? s : s.markAsFailed());
  }

  // Gatling 3.13 takes a fixed requestTimeout when an HTTP action is built.
  // Build its native action with this user's remaining time at dispatch. Checks,
  // cookies, transport cancellation and sample reporting still belong to Gatling.
  public static ActionBuilder timed(HttpRequestActionBuilder request) {
    return () -> (context,next) -> {
      Action ordinary = request.asScala().build(context,next);
      long configured = context.coreComponents().configuration().http().requestTimeout().toMillis();
      return new Action() {
        public String name() { return ordinary.name(); }
        public Logger logger() { return ordinary.logger(); }
        public void com$typesafe$scalalogging$StrictLogging$_setter_$logger_$eq(Logger unused) {}
        public void execute(io.gatling.core.session.Session raw) {
          Session s = new Session(raw);
          long deadline = state(s).deadline();
          long remaining = deadline == Long.MAX_VALUE ? Long.MAX_VALUE : deadline - now();
          if (STOP.exists() || remaining <= 0) {
            next.$bang(s.markAsFailed().asScala());
          } else if (deadline == Long.MAX_VALUE || (configured > 0 && configured <= remaining)) {
            ordinary.$bang(raw);
          } else {
            request.requestTimeout(Duration.ofMillis(remaining)).asScala().build(context,next).$bang(raw);
          }
        }
      };
    };
  }

  public static Duration delay(Session s, long ms) {
    long end = state(s).deadline();
    return Duration.ofMillis(end == Long.MAX_VALUE ? ms : Math.max(0, Math.min(ms,end-now())));
  }

  private static final Pattern PRIVATE_TEXT = Pattern.compile(
      "(?i)\\b(?:Bearer|Basic)\\s+\\S+|https?://[^\\s\"']+|\\beyJ[\\w-]*\\.[\\w-]*\\.[\\w-]*"
      + "|\\b[\\w.%+-]+@[\\w.-]+\\.[a-z]{2,}\\b|\\b\\w*(?:password|passwd|secret|token|authorization|cookie|api[_-]?key|signature)\\w*\\s*[:=]\\s*[^\\r\\n]*");

  // Never send credential fields, or their values repeated in public fields.
  private static boolean scrub(JsonNode node, Set<String> secrets, int depth) {
    require(depth <= 16);
    boolean removed = false;
    var fields = node.fields();
    while (fields.hasNext()) {
      var field = fields.next();
      String name = field.getKey();
      if (SENSITIVE.matcher(name).find()) {
        require(field.getValue().isValueNode());
        if (field.getValue().isTextual() || field.getValue().isNumber()) secrets.add(field.getValue().asText());
        fields.remove();
        removed = true;
      }
    }
    for (JsonNode child : node) removed |= scrub(child,secrets,depth+1);
    return removed;
  }

  private static CapturedEvidence masked(Response response, Session session) throws Exception {
    var data = evidence(response,session,"iteration");
    String body = (String) data.get("body");
    boolean redacted;
    if (body.stripLeading().matches("(?s)[\\[{\"].*")) {
      var tree = STRICT.readTree(body);
      var secrets = new HashSet<String>();
      redacted = scrub(tree,secrets,0);
      body = JSON.writeValueAsString(tree);
      try (var parser = JSON.getFactory().createParser(body)) {
        for (JsonToken token; (token = parser.nextToken()) != null;)
          if (token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING || token.isNumeric()) {
            inspect(parser.getText(),secrets);
            require(!PRIVATE_TEXT.matcher(parser.getText()).find());
          }
      }
    } else {
      require(!body.stripLeading().startsWith("<"));
      String clean = PRIVATE_TEXT.matcher(body).replaceAll("[REDACTED]");
      redacted = !body.equals(clean);
      body = clean;
    }
    require(body.getBytes(StandardCharsets.UTF_8).length <= 32768);
    return new CapturedEvidence(Map.of("status",data.get("status"),"body",body),redacted);
  }

  public static HttpRequestActionBuilder capture(HttpRequestActionBuilder request) {
    return request.checkIf((response,s) -> {
      var row = state(s);
      try { row.evidence = masked(response,s); }
      catch (Exception unsafe) { row.evidence = null; }
      return true;
    }).then(bodyBytes().exists());
  }

  private static CompletableFuture<JsonNode> control(Map<String,Object> frame, long deadline) {
    return control(frame,deadline,false);
  }

  private static CompletableFuture<JsonNode> control(Map<String,Object> frame, long deadline, boolean redacted) {
    require(!STOP.exists());
    return post(frame,deadline == Long.MAX_VALUE ? TIMEOUT : Math.min(TIMEOUT,deadline-now()),redacted);
  }

  private static CompletableFuture<JsonNode> post(Map<String,Object> frame, long timeout, boolean redacted) {
    try {
      byte[] bytes = JSON.writeValueAsBytes(frame);
      require(bytes.length <= 131072);
      var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+PORT+"/v3/control"))
          .header("Content-Type","application/json").header("Authorization","Bearer "+TOKEN)
          .timeout(Duration.ofMillis(timeout));
      if (redacted) builder.header("X-MiniPerf-Redacted","1");
      var request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
      var pending = CLIENT.sendAsync(request,info -> new Reply(16384));
      return pending.thenApply(reply -> {
        try {
          require(reply.statusCode() == 200);
          var json = STRICT.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString());
          require(json.isObject() && json.path("schemaVersion").isInt() && json.path("schemaVersion").intValue() == 3);
          if ("observation".equals(frame.get("kind"))) {
            require(json.size() == 4 && "decision".equals(json.path("kind").textValue())
                && frame.get("observationId").equals(json.path("observationId").textValue()) && json.has("value"));
          } else require(json.size() == 2 && "acknowledgement".equals(json.path("kind").textValue()));
          return json;
        } catch (java.io.IOException invalid) { throw new IllegalArgumentException(ERROR); }
      }).orTimeout(timeout,TimeUnit.MILLISECONDS).whenComplete((result,error) -> {
        if (error != null) pending.cancel(true);
      });
    } catch (Exception invalid) { return CompletableFuture.failedFuture(invalid); }
  }

  private static ChainBuilder exchange(java.util.function.Function<Session,CompletableFuture<?>> send) {
    ActionBuilder bridge = () -> (context,next) -> new Action() {
      public String name() { return "MiniPerf control"; }
      public Logger logger() { return next.logger(); }
      public void com$typesafe$scalalogging$StrictLogging$_setter_$logger_$eq(Logger unused) {}
      public void execute(io.gatling.core.session.Session raw) {
        Session s = new Session(raw);
        CompletableFuture.completedFuture(s).thenCompose(user -> {
          require(!user.isFailed());
          return send.apply(user);
        }).whenComplete((reply,error) -> {
          if (error == null) next.$bang(s.set(KEY,false).asScala());
          else abort(s).whenComplete((ignored,failed) -> next.$bang(s.set(KEY,true).asScala()));
        });
      }
    };
    return exec(bridge).exec(crashLoadGeneratorIf(ERROR,s -> s.getBoolean(KEY))).exec(s -> s.remove(KEY));
  }

  public static ChainBuilder handshake() {
    require(System.getProperty("jdk.httpclient.HttpClient.log","").isEmpty()
        && !Boolean.getBoolean("jdk.internal.httpclient.debug")
        && TOKEN != null && TOKEN.matches("[A-Za-z0-9_-]{32,128}")
        && PORT != null && PORT.matches("[1-9][0-9]{0,4}") && Integer.parseInt(PORT) <= 65535);
    return exchange(s -> control(Map.of("schemaVersion",3,"kind","handshake","capability","aiControlV1"),Long.MAX_VALUE));
  }

  public static Session reset(Session s) { return s.set(STATE,new State()); }

  public static ChainBuilder begin(String node, String path, long timeout, String destination) {
    return begin(node,path,timeout,destination,"","");
  }

  public static ChainBuilder begin(String node, String path, long timeout, String destination, String kind, String slots) {
    return exchange(s -> {
      Visit v = new Visit();
      v.kind = kind; v.slots = slots;
      var row = state(s);
      var loop = new ArrayList<Integer>();
      for (Visit parent : row.stack) if (parent.bodies > 0) loop.add(parent.bodies);
      row.saved.remove(destination);
      v.deadline = timeout == 0 ? row.deadline() : Math.min(row.deadline(),now()+timeout);
      // Open the visit before dispatch so a refused or lost visit-start still gets a failure
      // receipt that lists every skipped slot.
      row.stack.addLast(v);
      return control(Map.of("schemaVersion",3,"kind","visit-start","visitId",v.id,"nodeId",node,
          "path",path,"user",s.getLong("__miniperf_control_user"),"iteration",s.getInt("iteration")+1,
          "loop",loop),v.deadline);
    });
  }

  public static ChainBuilder observe(String choices) {
    var labels = choices.isEmpty() ? Set.of() : Set.of(choices.split(","));
    return exchange(s -> {
      var row = state(s);
      Visit v = current(s);
      require(row.evidence != null);
      v.observation = nextAttempt();
      return control(Map.of("schemaVersion",3,"kind","observation","visitId",v.id,"observationId",v.observation,
          "attempt",++v.attempt,"evidence",row.evidence.data),v.deadline,row.evidence.redacted).thenCompose(reply -> {
        var value = reply.get("value");
        require(labels.isEmpty() ? value.isBoolean() : value.isTextual() && labels.contains(value.textValue()));
        return control(Map.of("schemaVersion",3,"kind","acknowledgement","visitId",v.id,
            "observationId",v.observation),v.deadline).thenAccept(ack -> {
              require(now() < v.deadline && !STOP.exists());
              v.value = value;
            });
      });
    });
  }

  public static boolean selected(Session s) { return current(s).value.booleanValue(); }
  public static String label(Session s) { return current(s).value.textValue(); }
  public static boolean saved(Session s, String name, String expected) {
    JsonNode value = state(s).saved.get(name);
    require(value != null && (expected == null ? value.isBoolean() : value.isTextual()));
    return expected == null ? value.booleanValue() : expected.equals(value.textValue());
  }

  public static ChainBuilder refresh(HttpRequestActionBuilder request, String[] headers) {
    for (int i = 0; i < headers.length; i += 2) {
      String value = headers[i+1];
      request = request.header(headers[i], s -> value);
    }
    return guard().exec(timed(capture(request))).exec(observe(""));
  }

  public static Session body(Session s) { current(s).bodies++; return s; }
  public static boolean more(Session s, int maximum, boolean onTrue) {
    Visit v = current(s);
    v.atLimit = v.attempt == maximum;
    return v.attempt < maximum && (v.value == null || selected(s) == onTrue);
  }
  public static Duration interval(Session s, long ms) { return delay(s,current(s).attempt == 0 ? 0 : ms); }

  private static List<String> skippedSlots(Visit v, String kind, String slots) {
    var skipped = new ArrayList<String>();
    if (!slots.isEmpty() && v.bodies == 0) skipped.addAll(List.of(slots.split(",")));
    if (v.value != null && kind.equals("if")) skipped.remove(v.value.booleanValue() ? "then" : "else");
    if (v.value != null && kind.equals("switch")) skipped.remove("cases." + v.value.textValue());
    return skipped;
  }

  public static ChainBuilder end(String kind, String destination, String slots) {
    return exchange(s -> {
      Visit v = current(s);
      require(v.value != null && now() < v.deadline && !STOP.exists());
      boolean needsMore = kind.equals("while") ? selected(s)
          : (kind.equals("until") || kind.equals("waitFor")) && !selected(s);
      require(!needsMore || v.atLimit);
      var frame = terminal(v,needsMore ? "operational_failure" : "passed",skippedSlots(v,kind,slots));
      if (needsMore) frame.put("exhausted",true);
      state(s).stack.removeLast();
      return control(frame,v.deadline).thenAccept(ack -> {
        require(!needsMore);
        if (!destination.isEmpty()) state(s).saved.put(destination,v.value);
      });
    });
  }

  private static Map<String,Object> terminal(Visit v, String outcome, List<String> skipped) {
    Map<String,Object> frame = new HashMap<>(Map.of("schemaVersion",3,"kind","terminal","visitId",v.id,
        "outcome",outcome,"bodyCount",v.bodies,"skippedSlots",skipped));
    frame.put("observationId",v.observation);
    return frame;
  }

  // An interrupted body has no successful terminal. Close open visits inside out.
  private static CompletableFuture<?> abort(Session s) {
    State row = s.contains(STATE) ? state(s) : null;
    if (row == null || row.stack.isEmpty()) return CompletableFuture.completedFuture(null);
    Visit v = row.stack.removeLast();
    var frame = terminal(v,STOP.exists() ? "cancelled" : "operational_failure",skippedSlots(v,v.kind,v.slots));
    return post(frame,TIMEOUT,false).thenCompose(ack -> abort(s));
  }

  public static ChainBuilder finish() {
    return exchange(s -> {
      require(state(s).stack.isEmpty() && !s.isFailed());
      return CompletableFuture.completedFuture(null);
    });
  }`;
