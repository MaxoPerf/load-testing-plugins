// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.request

import com.maxoperf.gatling.grpc.HeaderPair
import io.gatling.core.session.{Expression, ExpressionSuccessWrapper}
import io.grpc.CallOptions

import java.util.concurrent.TimeUnit
import scala.concurrent.duration._

case class CallAttributes(
  callOptions: Expression[CallOptions] = CallOptions.DEFAULT.expressionSuccess,
  reversedHeaders: List[HeaderPair[_]] = Nil,
  deadline: FiniteDuration = CallAttributes.DefaultDeadline
) {

  /** The call options of one call: those of the user, with a deadline if they have none. */
  def withDeadline(options: CallOptions): CallOptions =
    if (options.getDeadline ne null) options
    else options.withDeadlineAfter(deadline.toNanos, TimeUnit.NANOSECONDS)
}

object CallAttributes {
  /** Without a deadline, a server that never answers holds the virtual user forever. */
  final val DefaultDeadline: FiniteDuration = 60.seconds
}
