// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.stream

import io.gatling.commons.validation.Validation
import io.gatling.core.action.Action
import io.gatling.core.session.Session

trait Cancellable {
  val streamName: String
  def cancel(mainSession: Session, next: Action): Unit
}

trait ClientStreamer[Req] {
  def onReq(req: Req): Validation[Unit]
}
