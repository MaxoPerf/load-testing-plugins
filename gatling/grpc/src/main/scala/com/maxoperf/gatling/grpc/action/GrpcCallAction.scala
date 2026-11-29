// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.{ClientCalls, Compat}
import com.maxoperf.gatling.grpc.check.GrpcResponse
import com.maxoperf.gatling.grpc.ext.EventLoopHelper._
import com.maxoperf.gatling.grpc.protocol.Statuses.{MultipleResponses, NoResponses}
import com.maxoperf.gatling.grpc.request.UnaryResponse
import com.maxoperf.gatling.grpc.util.{GrpcStringBuilder, delayedParsing, failureMessage, statusCodeOption}
import io.gatling.commons.stats.{KO, OK}
import io.gatling.commons.util.Clock
import io.gatling.commons.util.StringHelper.Eol
import io.gatling.commons.validation.Validation
import io.gatling.core.action.Action
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.stats.StatsEngine
import io.gatling.core.structure.ScenarioContext
import io.grpc._

class GrpcCallAction[Req, Res](
  builder: GrpcCallActionBuilder[Req, Res],
  ctx: ScenarioContext,
  override val next: Action
) extends UnaryResponse[Req, Res](builder, ctx) {
  override def loggingClass: Class[_] = getClass

  override val clock: Clock = ctx.coreComponents.clock
  override val statsEngine: StatsEngine = ctx.coreComponents.statsEngine

  override val name: String = genName("grpcCall")
  override val requestName: Expression[String] = builder.requestName
  private[this] val payload = builder.payload

  override def sendRequest(session: Session): Validation[Unit] =
    for {
      name <- requestName(session)
      headers <- resolveHeaders(session)
      resolvedPayload <- payload(session)
      options <- callOptions(session)
    } yield {
      val call = newCall(session, options)
      ClientCalls.asyncUnaryRequestCall(
        call, headers, resolvedPayload,
        new ContinuingListener(session, name, clock.nowMillis, headers, resolvedPayload),
        streamingResponse = false
      )
    }

  /**
   * After the call ends, [[onClose]] is called, then the execution continues at [[run]] in the
   * session event loop and finally forwards to the next action.
   *
   * See `io.grpc.stub.ClientCalls.UnaryStreamToFuture`.
   *
   * @param session         the virtual user
   * @param fullRequestName the resolved request name
   * @param startTimestamp  start of the call
   * @param headers         for logging
   * @param payload         for logging
   */
  class ContinuingListener(
    session: Session,
    fullRequestName: String,
    startTimestamp: Long,
    headers: Metadata,
    payload: Req
  ) extends ClientCall.Listener[Any] with Runnable {
    // null if failed;
    // Res if we need the value in checks or trace logging;
    // Array[Byte] if we may need logging; Unit if neither
    private[this] var body: Any = _

    private[this] var grpcStatus: Status = _
    private[this] var trailers: Metadata = _
    private[this] var endTimestamp = 0L

    override def onHeaders(headers: Metadata): Unit = {}

    override def onMessage(message: Any): Unit = {
      if (null != body) {
        throw MultipleResponses
      }
      this.body = message
    }

    override def onClose(status: Status, trailers: Metadata): Unit = {
      endTimestamp = clock.nowMillis
      this.trailers = trailers
      grpcStatus = if (status.isOk && null == body) NoResponses else status

      // run() in session event loop
      session.eventLoop.checkAndExecute(this)
    }

    override def run(): Unit = {
      val (checkSaveUpdated, checkError) =
        Compat.applyChecks(new GrpcResponse(body, grpcStatus, trailers), session, resolvedChecks)

      val status = if (checkError.isEmpty) OK else KO
      val errorMessage = failureMessage(grpcStatus, checkError.map(_.message))

      val withStatus = if (status == KO) checkSaveUpdated.markAsFailed else checkSaveUpdated
      statsEngine.logResponse(
        withStatus.scenario,
        withStatus.groups,
        fullRequestName,
        startTimestamp = startTimestamp,
        endTimestamp = endTimestamp,
        status = status,
        responseCode = statusCodeOption(grpcStatus.getCode.value()),
        message = errorMessage
      )
      val newSession = withStatus.logGroupRequestTimings(startTimestamp = startTimestamp, endTimestamp = endTimestamp)

      def dump = {
        val bodyParsed = delayedParsing(body, responseMarshaller)

        Compat
          .stringBuilder()
          .append(Eol)
          .appendWithEol(">>>>>>>>>>>>>>>>>>>>>>>>>>")
          .appendWithEol("Request:")
          .appendWithEol(s"$fullRequestName: $status ${errorMessage.getOrElse("")}")
          .appendWithEol("=========================")
          .appendSession(session)
          .appendWithEol("=========================")
          .appendWithEol("gRPC request:")
          .appendRequest(payload, headers)
          .appendWithEol("=========================")
          .appendWithEol("gRPC response:")
          .appendResponse(bodyParsed, grpcStatus, trailers)
          .append("<<<<<<<<<<<<<<<<<<<<<<<<<")
          .toString
      }

      if (status == KO) {
        logger.debug(s"Request '$fullRequestName' failed for user ${session.userId}: ${errorMessage.getOrElse("")}")
        if (!logger.underlying.isTraceEnabled) {
          logger.debug(dump)
        }
      }
      logger.trace(dump)

      next ! newSession
    }
  }

}
