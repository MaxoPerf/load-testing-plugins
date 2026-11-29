// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.protocol

import io.grpc.Status

object Statuses {
  final val MultipleResponses =
    Status.INTERNAL
      .withDescription("More than one value received for unary call")
      .asRuntimeException

  final val NoResponses =
    Status.INTERNAL.withDescription("No value received for unary call")
}
