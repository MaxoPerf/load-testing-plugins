// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.check.GrpcResponse.GrpcStreamEnd
import com.maxoperf.gatling.grpc.check.{StatusExtract, StreamCheck}
import com.maxoperf.gatling.grpc.request.{Call, CallDefinition}
import io.gatling.commons.validation.Validation
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.structure.ScenarioContext
import org.slf4j.LoggerFactory

/**
 * See also [[UnaryResponseBuilder]]
 */
trait StreamStartBuilder[Self, Req, Res] extends CallDefinition[Self, Req, Res] {
  override type Wrap[T] = T
  override type Check[T] = StreamCheck[T]

  private[gatling] val endChecks: List[StreamCheck[GrpcStreamEnd]]

  def endCheck(value: StreamCheck[GrpcStreamEnd]*): Self

  def endCheckIf(condition: Expression[Boolean])(endChecks: StreamCheck[GrpcStreamEnd]*): Self =
    endCheck(endChecks.map(_.checkIf(condition)): _*)

  def endCheckIf(condition: (GrpcStreamEnd, Session) => Validation[Boolean])(endChecks: StreamCheck[GrpcStreamEnd]*): Self =
    endCheck(endChecks.map(_.checkIf(condition)): _*)
}

abstract class StreamStartAction[Req, Res](
  ctx: ScenarioContext,
  builder: StreamStartBuilder[_, Req, Res]
) extends Call[Req, Res](ctx, builder.callAttributes, builder.method) {
  // We call logger.debug when status is KO
  // that implies builder.checks.nonEmpty and we eagerly parse
  // So either the received message is eagerly parsed or discarded
  override protected def mayNeedDelayedParsing: Boolean = false

  override protected def needParsed: Boolean =
    builder.checks.nonEmpty ||
      // If trace is enabled, we always log the response. No need to delay parsing
      LoggerFactory.getLogger(callClass.getName).isTraceEnabled

  protected def callClass: Class[_]

  // without a status check of their own that runs, only status OK passes
  protected val endChecks: List[StreamCheck[GrpcStreamEnd]] =
    if (builder.endChecks.exists(_.scope.checksStatus)) builder.endChecks :+ StatusExtract.FallbackStreamCheck
    else StatusExtract.DefaultStreamCheck :: builder.endChecks

}
