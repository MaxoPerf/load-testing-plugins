import com.maxoperf.gatling.MaxoPerf
import io.gatling.core.Predef._
import io.gatling.http.Predef._
import scala.concurrent.duration._

/** A fixed pool of users; how many work, how fast and which path can change while it runs. */
class LiveControlSimulation extends Simulation {

  private val baseUrl = System.getProperty("baseUrl", "http://localhost:8080")
  private val maxUsers = Integer.getInteger("peakLoad", 20).intValue
  private val durationSeconds = Integer.getInteger("durationSeconds", 60).intValue

  private val scn = scenario("live-controlled").during(durationSeconds.seconds) {
    doIfOrElse(session => MaxoPerf.admitted(session.userId)) {
      // Read inside the lambda: a value read outside it is frozen when the simulation is built.
      pace(_ => MaxoPerf.paceMillis().millis)
        .exec(http("get").get(_ => MaxoPerf.property("path", "/")))
    } {
      pause(1.second)
    }
  }

  setUp(scn.inject(atOnceUsers(maxUsers))).protocols(http.baseUrl(baseUrl))
}
