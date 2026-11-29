// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.check

import com.maxoperf.gatling.grpc.check.GrpcCheck.Scope
import io.gatling.commons.validation.Validation
import io.gatling.core.check.{Check, CheckResult}
import io.gatling.core.session.{Expression, Session}

import java.util.{Map => JMap}
import scala.annotation.unchecked.uncheckedVariance

case class StreamCheck[-T](
  wrapped: Check[T@uncheckedVariance], scope: Scope
) extends CheckWithSelfType[T, StreamCheck[T]] {

  override def check(response: T, session: Session, cache: JMap[Any, Any]): Validation[CheckResult] =
    wrapped.check(response, session, cache)
  override def checkIf(condition: Expression[Boolean]): StreamCheck[T] =
    copy[T](wrapped = wrapped.checkIf(condition))

  override def checkIf(condition: (T@uncheckedVariance, Session) => Validation[Boolean]): StreamCheck[T] =
    copy[T](
      wrapped = wrapped.checkIf(condition),
      // a check of the stream's messages keeps its scope, anything else is a check of the stream end
      scope = if (scope.checksValue) scope else GrpcCheck.Close
    )
}
