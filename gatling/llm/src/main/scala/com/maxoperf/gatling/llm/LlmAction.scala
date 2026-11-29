package com.maxoperf.gatling.llm

import io.gatling.commons.stats.{KO, OK}
import io.gatling.commons.util.Clock
import io.gatling.commons.validation._
import io.gatling.core.action.{Action, RequestAction}
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.stats.StatsEngine
import io.gatling.core.util.NameGen
import java.time.Duration
import scala.util.control.NonFatal

final class LlmAction(
    val requestName: Expression[String],
    provider: String,
    baseUrl: Expression[String],
    apiKey: Option[Expression[String]],
    model: Expression[String],
    messages: Seq[(Expression[String], Expression[String])],
    extraBody: Option[Expression[String]],
    includeUsage: Boolean,
    timeout: Duration,
    ttftRow: Boolean,
    val statsEngine: StatsEngine,
    val clock: Clock,
    val next: Action
) extends RequestAction
    with NameGen {

  override val name: String = genName("llm")

  // A Failure takes Gatling's own path for requests that cannot be built: nothing is sent.
  override def sendRequest(session: Session): Validation[Unit] =
    for {
      sampleName <- requestName(session)
      url <- baseUrl(session)
      key <- optional(apiKey, session)
      model <- model(session)
      messages <- resolve(session)
      extra <- optional(extraBody, session)
      body <- body(model, messages, extra)
      request <- LlmTransport.request(provider, url, key, body, timeout) match {
        case Right(request) => request.success
        case Left(message)  => message.failure
      }
    } yield {
      val start = clock.nowMillis
      val loop = session.eventLoop
      // A call cut off because the test is stopping is not recorded.
      LlmTransport.send(
        request,
        provider,
        loop,
        result => if (!loop.isShuttingDown) loop.execute(() => record(sampleName, session, start, result))
      )
    }

  private def optional(expression: Option[Expression[String]], session: Session): Validation[Option[String]] =
    expression match {
      case Some(value) => value(session).map(Some(_))
      case None        => None.success
    }

  private def resolve(session: Session): Validation[Vector[(String, String)]] =
    messages.foldLeft(Vector.empty[(String, String)].success: Validation[Vector[(String, String)]]) {
      case (done, (role, content)) =>
        for {
          all <- done
          r <- role(session)
          c <- content(session)
        } yield all :+ ((r, c))
    }

  private def body(model: String, messages: Seq[(String, String)], extra: Option[String]): Validation[Array[Byte]] =
    try LlmBody.json(provider, model, messages, extra, includeUsage).success
    catch { case NonFatal(_) => "config_error: invalid_extra_body".failure }

  private def record(requestName: String, session: Session, start: Long, result: LlmResult): Unit = {
    val end = start + result.durationMs
    statsEngine.logResponse(
      session.scenario,
      session.groups,
      requestName,
      start,
      end,
      if (result.ok) OK else KO,
      result.errorCode.orElse(Some(result.status.toString)),
      result.errorCode
    )
    if (ttftRow) result.ttftMs.foreach { ttft =>
      statsEngine.logResponse(
        session.scenario,
        session.groups,
        requestName + " [ttft]",
        start,
        start + ttft,
        OK,
        Some(result.status.toString),
        None
      )
    }
    val attributes: Seq[(String, Option[Any])] = Seq(
      "duration_ms" -> Some(result.durationMs),
      "ttft_ms" -> result.ttftMs,
      "input_tokens" -> result.inputTokens,
      "output_tokens" -> result.outputTokens,
      "inter_token_latency_ms" -> result.interTokenLatencyMs,
      "output_tokens_per_second" -> result.outputTokensPerSecond,
      "error_code" -> result.errorCode
    )
    val updated = attributes
      .foldLeft(session) {
        case (s, (key, Some(value))) => s.set(key, value)
        case (s, (key, None))        => s.remove(key)
      }
      .logGroupRequestTimings(start, end)
    next ! (if (result.ok) updated else updated.markAsFailed)
  }
}
