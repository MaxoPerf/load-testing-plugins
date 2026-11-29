import com.maxoperf.gatling.llm.Predef._
import io.gatling.core.Predef._
import scala.concurrent.duration._

/** Each user sends one streaming chat request. Point it only at a system you may load test. */
class LlmSimulation extends Simulation {

  private val chat = llm("chat").openai
    .baseUrl(System.getProperty("baseUrl", "http://localhost:8080/openai/v1")) // includes /v1
    .apiKey(sys.env.getOrElse("LLM_API_KEY", "mock-key"))
    .model(System.getProperty("model", "mock-ok"))
    .message("user", "Say hello to user #{user}")
    .extraBody("""{"temperature":0.2}""")
    .requestTimeout(30.seconds)
    .ttftRow

  private val scn = scenario("llm")
    .exec(session => session.set("user", session.userId))
    .exec(chat)
    .doIf(session => session.contains("ttft_ms")) {
      exec { session =>
        println(s"first token after ${session("ttft_ms").as[Long]} ms")
        session
      }
    }

  setUp(scn.inject(rampUsers(10).during(5.seconds)))
}
