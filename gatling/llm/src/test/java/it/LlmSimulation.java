package it;

import static com.maxoperf.gatling.llm.javaapi.LlmDsl.llm;
import static io.gatling.javaapi.core.CoreDsl.atOnceUsers;
import static io.gatling.javaapi.core.CoreDsl.details;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.group;
import static io.gatling.javaapi.core.CoreDsl.scenario;

import com.maxoperf.gatling.llm.javaapi.LlmJavaBuilder;
import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.core.Simulation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;

/**
 * Java DSL against the mock server. {@code -Dit.mode=hang} leaves a call in flight when the run ends.
 * The session after each step is appended to the {@code it.marker} file.
 */
public class LlmSimulation extends Simulation {

  private static final List<String> ATTRIBUTES =
      List.of(
          "duration_ms",
          "ttft_ms",
          "input_tokens",
          "output_tokens",
          "inter_token_latency_ms",
          "output_tokens_per_second",
          "error_code");

  private final Path marker = Paths.get(System.getProperty("it.marker"));
  private final String mock = "http://localhost:" + System.getProperty("it.target.port");

  public LlmSimulation() {
    if ("hang".equals(System.getProperty("it.mode"))) {
      setUp(
              scenario("llm-hang")
                  .exec(session -> session.set("word", "hi"))
                  .exec(openai("warm", "mock-ok"))
                  .exec(openai("hung", "mock-hang"))
                  .exec(mark("after-hang"))
                  .injectOpen(atOnceUsers(1)))
          .maxDuration(Duration.ofSeconds(3))
          .assertions(
              global().allRequests().count().is(1L), global().failedRequests().count().is(0L));
      return;
    }
    ChainBuilder calls =
        exec(session -> session.set("word", "hi \"there\"").set("model", "mock-ok"))
            .exec(openai("chat", "#{model}").ttftRow())
            .exec(mark("ok"))
            .exec(openai("chat", "mock-truncated").ttftRow())
            .exec(mark("truncated"))
            .exec(
                llm("chat")
                    .anthropic()
                    .baseUrl(mock + "/anthropic")
                    .apiKey(System.getenv("IT_API_KEY"))
                    .model("mock-http-500")
                    .message("user", "Say #{word}")
                    .ttftRow())
            .exec(mark("http-500"))
            .exec(openai("badkey", "mock-ok").apiKey(System.getenv("IT_API_KEY") + "\nx"))
            .exec(openai("badurl", "mock-ok").baseUrl("nope"))
            .exec(openai("badbody", "mock-ok").extraBody("[#{word}"))
            .exec(openai("missing", "#{noSuchAttribute}"))
            .exec(mark("unbuildable"));

    setUp(scenario("llm").exec(group("g").on(calls)).exec(mark("end")).injectOpen(atOnceUsers(1)))
        .assertions(
            details("g", "chat").allRequests().count().is(3L),
            details("g", "chat").failedRequests().count().is(2L),
            details("g", "chat [ttft]").allRequests().count().is(1L),
            details("g", "chat [ttft]").failedRequests().count().is(0L),
            // Nothing else was recorded as a request.
            global().allRequests().count().is(4L));
  }

  private LlmJavaBuilder openai(String name, String model) {
    return llm(name)
        .openai()
        .baseUrl(mock + "/openai/v1")
        .apiKey(System.getenv("IT_API_KEY"))
        .model(model)
        .message("user", "Say #{word}")
        .extraBody("{\"temperature\":0.2}")
        .includeUsage(true)
        .requestTimeout(Duration.ofSeconds(30));
  }

  private ChainBuilder mark(String step) {
    return exec(session -> write(step, session));
  }

  private Session write(String step, Session session) {
    StringBuilder line = new StringBuilder(step).append(" failed=").append(session.isFailed());
    for (String name : ATTRIBUTES) {
      if (session.contains(name)) {
        Object value = session.get(name);
        line.append(' ').append(name).append('=');
        line.append(value.getClass().getSimpleName()).append(':').append(value);
      }
    }
    try {
      Files.writeString(
          marker,
          line.append('\n'),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return session;
  }
}
