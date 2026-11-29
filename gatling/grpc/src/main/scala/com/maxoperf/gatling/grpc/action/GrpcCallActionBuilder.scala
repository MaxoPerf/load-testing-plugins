// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.check.GrpcCheck
import com.maxoperf.gatling.grpc.request.CallAttributes
import io.gatling.core.action.Action
import io.gatling.core.session.Expression
import io.gatling.core.structure.ScenarioContext
import io.grpc.MethodDescriptor

case class GrpcCallActionBuilder[Req, Res](
  requestName: Expression[String],
  private[gatling] override val method: MethodDescriptor[Req, Res],
  payload: Expression[Req],
  private[gatling] override val callAttributes: CallAttributes = CallAttributes(),
  private[gatling] override val checks: List[GrpcCheck[Res]] = Nil
) extends UnaryResponseBuilder[GrpcCallActionBuilder[Req, Res], Req, Res] {

  override def build(ctx: ScenarioContext, next: Action): Action = new GrpcCallAction(this, ctx, next)

  override def check(checks: GrpcCheck[Res]*): GrpcCallActionBuilder[Req, Res] =
    copy(checks = this.checks ::: checks.toList)

  override private[gatling] def withCallAttributes(callAttributes: CallAttributes): GrpcCallActionBuilder[Req, Res] =
    copy(callAttributes = callAttributes)
}
