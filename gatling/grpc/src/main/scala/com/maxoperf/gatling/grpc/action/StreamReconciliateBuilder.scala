// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.stream.StreamCall
import com.maxoperf.gatling.grpc.stream.StreamCall.WaitType
import io.gatling.commons.validation.{SuccessWrapper, Validation}
import io.gatling.core.action.Action
import io.gatling.core.action.builder.ActionBuilder
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.structure.ScenarioContext

class StreamReconciliateBuilder(
  requestName: Expression[String],
  streamName: Expression[String],
  direction: String,
  waitFor: WaitType
) extends ActionBuilder {
  override def build(ctx: ScenarioContext, next: Action): Action =
    new StreamMessageAction(requestName, streamName, ctx, next, baseName = "StreamReconciliate", direction) {
      override def sendRequest(session: Session): Validation[Unit] =
        fetchCall(classOf[StreamCall[_, _, _]], session)
          .flatMap(_.reconcile(session, this.next, waitFor).success)
    }
}
