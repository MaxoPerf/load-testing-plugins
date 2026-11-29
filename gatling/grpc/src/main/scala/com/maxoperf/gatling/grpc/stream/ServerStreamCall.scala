// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.stream

import com.maxoperf.gatling.grpc.ClientCalls
import com.maxoperf.gatling.grpc.check.GrpcResponse.GrpcStreamEnd
import com.maxoperf.gatling.grpc.check.StreamCheck
import com.maxoperf.gatling.grpc.stream.StreamCall.{Receiving, ServerStreamState}
import io.gatling.core.session.Session
import io.gatling.core.structure.ScenarioContext
import io.grpc.{ClientCall, Metadata, Status}

import scala.util.control.NonFatal

class ServerStreamCall[Req, Res](
  requestName: String,
  streamName: String,
  call: ClientCall[Req, Any],
  headers: Metadata,
  payload: Req,
  ctx: ScenarioContext,
  startingSession: Session,
  checks: List[StreamCheck[Res]],
  endChecks: List[StreamCheck[GrpcStreamEnd]]
) extends StreamCall[Req, Res, ServerStreamState](
  requestName = requestName,
  streamName = streamName,
  initState = Receiving,
  startingSession,
  call,
  checks,
  endChecks,
  ctx.coreComponents.statsEngine
) {

  {
    val clock = ctx.coreComponents.clock
    try {
      val listener = new StreamListener(this, clock, streamSession.eventLoop)
      callStartTime = clock.nowMillis
      ClientCalls.asyncUnaryRequestCall(
        call, headers, payload, listener,
        streamingResponse = true
      )
    } catch {
      case NonFatal(e) =>
        onServerCompleted(Status.ABORTED.withCause(e), new Metadata(), clock.nowMillis)
    }
  }
}
