import static com.maxoperf.gatling.llm.javaapi.LlmDsl.llm;
import static io.gatling.javaapi.core.CoreDsl.rampUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;

import io.gatling.javaapi.core.Simulation;
import java.time.Duration;

/** Each user sends one streaming chat request. Point it only at a system you may load test. */
public class LlmSimulation extends Simulation {

  {
    var chat =
        llm("chat")
            .openai()
            .baseUrl(System.getProperty("baseUrl", "http://localhost:8080/openai/v1")) // includes /v1
            .apiKey(System.getenv().getOrDefault("LLM_API_KEY", "mock-key"))
            .model(System.getProperty("model", "mock-ok"))
            .message("user", "Say hello to user #{user}")
            .extraBody("{\"temperature\":0.2}")
            .requestTimeout(Duration.ofSeconds(30))
            .ttftRow();

    var scn =
        scenario("llm")
            .exec(session -> session.set("user", session.userId()))
            .exec(chat)
            .exec(
                session -> {
                  if (session.contains("ttft_ms")) {
                    System.out.println("first token after " + session.getLong("ttft_ms") + " ms");
                  }
                  return session;
                });

    setUp(scn.injectOpen(rampUsers(10).during(Duration.ofSeconds(5))));
  }
}
