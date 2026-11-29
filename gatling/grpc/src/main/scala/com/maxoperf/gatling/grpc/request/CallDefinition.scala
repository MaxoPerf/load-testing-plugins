// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.request

import com.maxoperf.gatling.grpc
import com.maxoperf.gatling.grpc.HeaderPair
import com.maxoperf.gatling.grpc.check.CheckWithSelfType
import com.maxoperf.gatling.grpc.ext.ResponseExtract
import io.gatling.commons.validation.{Success, Validation}
import io.gatling.core.action.builder.ActionBuilder
import io.gatling.core.check.CheckBuilder.Find
import io.gatling.core.session.{Expression, Session}
import io.grpc.{CallOptions, Metadata, MethodDescriptor}

import scala.concurrent.duration.FiniteDuration

/**
 * Trait to reuse code for specifying checks and call options.
 *
 * @tparam Self Curiously Recurring Template Pattern
 * @tparam Req  request
 * @tparam Res  response
 */
trait CallDefinition[Self, Req, Res] extends ActionBuilder {
  // putting Self as a type member makes type inference dumber

  /**
   * Wraps around `Res` for checking.
   * `GrpcResponse[Res]` (which includes status and trailers) for client streams and unary calls;
   * simply `Res` for server and bidi-streams.
   */
  type Wrap[_]
  type Check[R] <: CheckWithSelfType[Wrap[R], Check[R]]

  private[gatling] def checks: List[Check[Res]]

  def check(checks: Check[Res]*): Self

  def checkIf(condition: Expression[Boolean])(thenChecks: Check[Res]*): Self =
    check(thenChecks.map(_.checkIf(condition)): _*)

  def checkIf(condition: (Wrap[Res], Session) => Validation[Boolean])(thenChecks: Check[Res]*): Self =
    check(thenChecks.map(_.checkIf(condition)): _*)

  // In fact they can be added to checks using .check
  // but the type Res cannot be inferred there
  def extract[X](
    f: Res => Validation[Option[X]])(
    ts: (Find[ResponseExtract, Res, X] => Check[Res])*
  ): Self = {
    val e = grpc.Predef.extract(f)
    check(ts.map(_.apply(e)): _*)
  }

  private[gatling] def callAttributes: CallAttributes

  private[gatling] def withCallAttributes(callAttributes: CallAttributes): Self

  def callOptions(callOptions: Expression[CallOptions]): Self =
    withCallAttributes(callAttributes.copy(callOptions = callOptions))

  /**
   * Sets call options of the call.
   *
   * @param callOptions is a call-by-name param, it will be run every time the call is executed.
   */
  def callOptions(callOptions: => CallOptions): Self =
    this.callOptions { _: Session => Success(callOptions) }

  /**
   * Time allowed for the whole call, counted from its start. Default 60 seconds.
   * A deadline set through `callOptions` wins.
   */
  def deadline(duration: FiniteDuration): Self =
    withCallAttributes(callAttributes.copy(deadline = duration))

  def header[T](key: Metadata.Key[T])(value: Expression[T]): Self =
    withCallAttributes(callAttributes.copy(
      reversedHeaders = HeaderPair(key, value) :: callAttributes.reversedHeaders
    ))

  private[gatling] val method: MethodDescriptor[Req, Res]
}
