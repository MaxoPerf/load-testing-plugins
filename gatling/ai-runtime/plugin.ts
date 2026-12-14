/** Emit MiniPerfRuntime.java for the Gatling 3.13 Java DSL. */
export function gatlingRuntimePlugin(stepIds:readonly string[],timeoutMs:number):string {
  if(!Array.isArray(stepIds)||!stepIds.length||new Set(stepIds).size!==stepIds.length||
     Array.from(stepIds).some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct Gatling runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid Gatling runtime timeout');
  return String.raw`import static io.gatling.javaapi.core.CoreDsl.*;
import io.gatling.javaapi.core.ActionBuilder;
import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.http.HttpRequestActionBuilder;
import io.gatling.http.response.Response;
import io.gatling.core.action.Action;
import com.fasterxml.jackson.core.JsonToken;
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
    require(iteration >= 0 && session.userId() > 0 && session.scenario().length() <= 128 &&
        !session.scenario().isEmpty() && session.scenario().chars().noneMatch(Character::isISOControl));
    return Map.of("vu",session.userId(), "iteration",iteration, "scenario",session.scenario(),
        "status",status, "body",body);
  }

  private static final class Reply implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> bytes = HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private int remaining = 1024;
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
  private static CompletableFuture<String> decide(byte[] data) {
    String path = V2 ? "/v2/evaluate" : "/evaluate";
    var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+PORT+path))
        .header("Content-Type","application/json").header("Authorization","Bearer "+TOKEN);
    String attempt = V2 ? nextAttempt() : null;
    if (V2) builder.header(ATTEMPT,attempt);
    var request = builder.timeout(Duration.ofMillis(TIMEOUT))
        .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
    var pending = CLIENT.sendAsync(request, info -> new Reply());
    return pending.thenApply(reply -> {
      if (reply.statusCode() == 504) return "MiniPerf runtime bridge timed out";
      require(reply.statusCode() == 200);
      if (V2) require(reply.headers().allValues(ATTEMPT).equals(List.of(attempt)));
      var match = VERDICT.matcher(new String(reply.body(), StandardCharsets.UTF_8));
      require(match.matches());
      return match.group(1).equals("pass") ? "" : "MiniPerf runtime assertion failed";
    }).orTimeout(TIMEOUT, TimeUnit.MILLISECONDS).exceptionally(error -> {
      pending.cancel(true);
      return error instanceof TimeoutException || error.getCause() instanceof HttpTimeoutException
          ? "MiniPerf runtime bridge timed out" : ERROR;
    });
  }

  private static final class Observation { Map<String,Object> data; }

  // Reuse a single response, serializing one observation at a time in source order.
  private static CompletableFuture<String> checkStep(Observation slot, String step) {
    try {
      var input = new HashMap<>(slot.data);
      input.put("stepId",step);
      byte[] data = JSON.writeValueAsBytes(input);
      require(data.length <= 131072);
      return decide(data);
    } catch (Exception invalid) {
      return CompletableFuture.completedFuture(ERROR);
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
      try { slot.data = evidence(response,session,counter); }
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
          CompletableFuture<String> pending = CompletableFuture.completedFuture("");
          for (String step : steps) {
            pending = pending.thenCompose(error -> error.isEmpty()
                ? checkStep(slot,step) : CompletableFuture.completedFuture(error));
          }
          pending.thenAccept(message -> next.$bang(clean.set(KEY,message).asScala()));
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
