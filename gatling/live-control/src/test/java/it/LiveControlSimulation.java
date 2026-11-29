package it;

import static io.gatling.javaapi.core.CoreDsl.asLongAs;
import static io.gatling.javaapi.core.CoreDsl.atOnceUsers;
import static io.gatling.javaapi.core.CoreDsl.doIfOrElse;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.pause;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import com.maxoperf.gatling.MaxoPerf;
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

/**
 * Five users hit the mock server while admitted and append one marker line per request. Ends when
 * the live property {@code stop} is {@code true}.
 */
public class LiveControlSimulation extends Simulation {

  private final Path marker = Paths.get(System.getProperty("it.marker"));

  public LiveControlSimulation() {
    String baseUrl = "http://localhost:" + System.getProperty("it.target.port");
    setUp(
            scenario("live-control")
                .exec(
                    asLongAs(s -> !"true".equals(MaxoPerf.property("stop", "false")))
                        .on(
                            doIfOrElse(s -> MaxoPerf.admitted(s.userId()))
                                .then(
                                    exec(
                                            http("get")
                                                .get("/oauth/stats")
                                                .check(status().is(200)))
                                        .exec(this::mark)
                                        .pause(Duration.ofMillis(100)))
                                .orElse(pause(Duration.ofMillis(100)))))
                .injectOpen(atOnceUsers(5)))
        .protocols(http.baseUrl(baseUrl))
        .maxDuration(Duration.ofSeconds(90))
        .assertions(global().failedRequests().count().is(0L));
  }

  private synchronized Session mark(Session session) {
    String line =
        "user=" + session.userId() + " flavor=" + MaxoPerf.property("flavor", "none") + "\n";
    try {
      Files.write(
          marker,
          line.getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return session;
  }
}
