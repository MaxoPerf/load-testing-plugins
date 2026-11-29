// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.stream

import com.maxoperf.gatling.grpc.Compat
import com.maxoperf.gatling.grpc.check.GrpcResponse.GrpcStreamEnd
import com.maxoperf.gatling.grpc.check.{GrpcResponse, StreamCheck}
import com.maxoperf.gatling.grpc.stream.StreamCall._
import com.maxoperf.gatling.grpc.util.{GrpcStringBuilder, failureMessage, statusCodeOption}
import com.typesafe.scalalogging.StrictLogging
import io.gatling.commons.stats.{KO, OK}
import io.gatling.commons.util.StringHelper.Eol
import io.gatling.commons.validation.{Failure, Validation}
import io.gatling.core.action.Action
import io.gatling.core.session.Session
import io.gatling.core.stats.StatsEngine
import io.grpc.{ClientCall, Metadata, Status}

import scala.util.control.NoStackTrace

/**
 * The state of a server or bidi stream, kept as a session attribute. One stream is one sample,
 * recorded when the stream ends: from the start of the call, failed if the status or a check of any
 * message failed. All methods run on the event loop of the virtual user.
 */
abstract class StreamCall[Req, Res, State >: Completed](
  requestName: String,
  override val streamName: String,
  initState: State,
  protected var streamSession: Session,
  val call: ClientCall[Req, Any],
  checks: List[StreamCheck[Res]],
  endChecks: List[StreamCheck[GrpcStreamEnd]],
  statsEngine: StatsEngine
) extends StrictLogging with Cancellable {

  protected var _state: State = initState
  protected var callStartTime: Long = _

  private[this] var failed = false
  private[this] var messageError: Option[String] = None

  logger.debug(s"Opening stream '$streamName': Scenario '${streamSession.scenario}', UserId #${streamSession.userId}")

  private[gatling] def onRes(res: Any): Unit = {
    // res is Unit if no check looks at it and trace logging is off
    val response = res.asInstanceOf[Res]

    call.request(1)

    val (newSession, checkError) = Compat.applyChecks(response, streamSession, checks)
    streamSession = newSession
    checkError.foreach { error =>
      failed = true
      if (messageError.isEmpty) messageError = Some(error.message)
    }

    def dump = {
      Compat
        .stringBuilder()
        .append(Eol)
        .appendWithEol(">>>>>>>>>>>>>>>>>>>>>>>>>>")
        .appendWithEol("Stream Message Check:")
        .appendWithEol(s"$requestName - $streamName: ${checkError.fold("OK")(_.message)}")
        .appendWithEol("=========================")
        .appendSession(streamSession)
        .appendWithEol("=========================")
        .appendWithEol("gRPC stream message:")
        .appendMessage(response)
        .append("<<<<<<<<<<<<<<<<<<<<<<<<<")
        .toString
    }

    if (checkError.isDefined) {
      logger.debug(s"Stream response for '$streamName' failed for user ${streamSession.userId}")
      if (!logger.underlying.isTraceEnabled) {
        logger.debug(dump)
      }
    }
    logger.trace(dump)

    if (waitType eq NextMessage) {
      val session = mainSession
      val next = mainCont

      mainSession = null
      mainCont = null
      waitType = NoWait

      rejoin(session, next, close = false)
    }
  }

  def onServerCompleted(grpcStatus: Status, trailers: Metadata, completeTimeMillis: Long): Unit = {
    _state = Completed(grpcStatus, trailers)
    val (newSession, endError) =
      Compat.applyChecks(new GrpcResponse(null, grpcStatus, trailers), streamSession, endChecks)
    streamSession = newSession

    val error = endError.map(_.message).orElse(messageError)
    val status = if (error.isEmpty) OK else KO
    val errorMessage = failureMessage(grpcStatus, error)
    if (status == KO) failed = true

    def dump = {
      Compat
        .stringBuilder()
        .append(Eol)
        .appendWithEol(">>>>>>>>>>>>>>>>>>>>>>>>>>")
        .appendWithEol("Stream Close:")
        .appendWithEol(s"$requestName - $streamName: $status ${errorMessage.getOrElse("")}")
        .appendWithEol("=========================")
        .appendSession(streamSession)
        .appendWithEol("=========================")
        .appendWithEol("gRPC stream completion:")
        .appendStatus(grpcStatus)
        .appendTrailers(trailers)
        .append("<<<<<<<<<<<<<<<<<<<<<<<<<")
        .toString
    }

    statsEngine.logResponse(
      streamSession.scenario,
      streamSession.groups,
      requestName = requestName,
      startTimestamp = callStartTime,
      endTimestamp = completeTimeMillis,
      status = status,
      responseCode = statusCodeOption(grpcStatus.getCode.value()),
      message = errorMessage
    )

    if (status == KO) {
      logger.debug(s"Stream '$streamName' failed for user ${streamSession.userId}: ${errorMessage.getOrElse("")}")
      if (!logger.underlying.isTraceEnabled) {
        logger.debug(dump)
      }
    }
    logger.trace(dump)

    if (mainSession ne null) {
      rejoin(mainSession, mainCont, close = true)
    }
  }

  private[this] var mainSession: Session = _
  private[this] var mainCont: Action = _
  private[this] var waitType: WaitType = NoWait

  /** Hands the virtual user on to `next`, now or when what it waits for has happened. */
  def reconcile(session: Session, next: Action, waitFor: WaitType): Unit = {
    val completed = _state.isInstanceOf[Completed]
    if (!completed && (waitFor ne NoWait)) {
      mainSession = session
      mainCont = next
      waitType = waitFor
    } else {
      rejoin(session, next, close = completed)
    }
  }

  def cancel(mainSession: Session, next: Action): Unit = {
    rejoin(mainSession, next, close = true)
    call.cancel(null, Cancelled)
  }

  private def rejoin(session: Session, next: Action, close: Boolean): Unit = {
    val marked = if (failed) session.markAsFailed else session
    next ! (if (close) marked.remove(streamName) else marked)
  }
}

object StreamCall {
  object Cancelled extends NoStackTrace

  sealed trait BidiStreamState
  sealed trait ServerStreamState

  case object BothOpen extends BidiStreamState

  /** Only the server still sends. */
  case object Receiving extends ServerStreamState with BidiStreamState

  case class Completed(status: Status, trailers: Metadata) extends ServerStreamState with BidiStreamState

  def ensureNoStream(session: Session, streamName: String, direction: String): Validation[Unit] =
    if (session.contains(streamName)) {
      Failure(s"Unable to create a new $direction stream with name $streamName: already exists")
    } else {
      Validation.unit
    }

  sealed trait WaitType
  case object NoWait extends WaitType
  case object NextMessage extends WaitType
  case object StreamEnd extends WaitType
}
