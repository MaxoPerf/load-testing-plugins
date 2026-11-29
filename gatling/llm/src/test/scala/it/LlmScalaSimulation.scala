package it

import com.maxoperf.gatling.llm.Predef._
import io.gatling.core.Predef._
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths, StandardOpenOption}
import scala.concurrent.duration._

/** Scala DSL; run with MAXOPERF_LLM_TTFT_ROW=1, so rows appear without `.ttftRow`. */
class LlmScalaSimulation extends Simulation {

  private val marker = Paths.get(System.getProperty("it.marker"))
  private val mock = "http://localhost:" + System.getProperty("it.target.port")

  private def chat(name: String, model: String) =
    llm(name).openai
      .baseUrl(mock + "/openai/v1")
      .apiKey(System.getenv("IT_API_KEY"))
      .model(model)
      .message("user", "Say #{word}")
      .extraBody("""{"temperature":0.2}""")
      .includeUsage(true)
      .requestTimeout(30.seconds)

  private def mark(step: String) = exec { session =>
    val keys = Seq("ttft_ms", "input_tokens", "output_tokens", "error_code").filter(session.contains)
    val line = (step +: keys).mkString(" ") + "\n"
    Files.write(marker, line.getBytes(UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    session
  }

  private val scn = scenario("llm-scala")
    .exec(session => session.set("word", "hi"))
    .exec(chat("chat", "mock-ok"))
    .exec(mark("ok"))
    .exec(chat("chat", "mock-truncated"))
    .exec(mark("truncated"))
    .exec(
      llm("chat").anthropic
        .baseUrl(mock + "/anthropic")
        .apiKey(System.getenv("IT_API_KEY"))
        .model("mock-ok")
        .message("user", "Say #{word}")
        .ttftRow
    )
    .exec(mark("anthropic"))
    .exec(chat("quiet", "mock-ok").ttftRow(false))

  setUp(scn.inject(atOnceUsers(1))).assertions(
    details("chat").allRequests.count.is(3L),
    details("chat [ttft]").allRequests.count.is(2L),
    details("quiet").allRequests.count.is(1L),
    global.allRequests.count.is(6L),
    global.failedRequests.count.is(1L)
  )
}
