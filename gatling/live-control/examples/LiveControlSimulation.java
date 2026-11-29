import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;

import com.maxoperf.gatling.MaxoPerf;
import io.gatling.javaapi.core.Simulation;
import java.time.Duration;

/** A fixed pool of users; how many work, how fast and which path can change while it runs. */
public class LiveControlSimulation extends Simulation {

  private static final String BASE_URL =
      System.getProperty("baseUrl", "http://localhost:8080");
  private static final int MAX_USERS = Integer.getInteger("peakLoad", 20);
  private static final int DURATION_SECONDS = Integer.getInteger("durationSeconds", 60);

  public LiveControlSimulation() {
    setUp(
            scenario("live-controlled")
                .during(Duration.ofSeconds(DURATION_SECONDS))
                .on(
                    doIfOrElse(s -> MaxoPerf.admitted(s.userId()))
                        .then(
                            pace(s -> MaxoPerf.pace())
                                .exec(
                                    http("get").get(s -> MaxoPerf.property("path", "/"))))
                        .orElse(pause(Duration.ofSeconds(1))))
                .injectOpen(atOnceUsers(MAX_USERS)))
        .protocols(http.baseUrl(BASE_URL));
  }
}
