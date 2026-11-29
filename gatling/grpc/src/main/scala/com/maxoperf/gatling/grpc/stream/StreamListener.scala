// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.stream

import com.maxoperf.gatling.grpc.Reflections
import com.maxoperf.gatling.grpc.ext.EventLoopHelper._
import com.maxoperf.gatling.grpc.stream.StreamCall.Cancelled
import io.gatling.commons.util.Clock
import io.grpc.{ClientCall, Metadata, Status}
import io.netty.channel.EventLoop

class StreamListener[Res](
  state: StreamCall[_, Res, _],
  clock: Clock,
  eventLoop: EventLoop
) extends ClientCall.Listener[Any] {
  override def onHeaders(headers: Metadata): Unit = {}

  // Every message, checked or not: a virtual user may be waiting for the next one.
  override def onMessage(message: Any): Unit =
    eventLoop.checkAndExecute { () => state.onRes(message) }

  override def onClose(status: Status, trailers: Metadata): Unit = {
    val receiveTime = clock.nowMillis
    // a cancelled stream, or one closed because its virtual user left, records nothing
    if ((status.getCause ne Cancelled) && (status ne Reflections.SHUTDOWN_NOW_STATUS)) {
      eventLoop.checkAndExecute { () => state.onServerCompleted(status, trailers, receiveTime) }
    }
  }
}
