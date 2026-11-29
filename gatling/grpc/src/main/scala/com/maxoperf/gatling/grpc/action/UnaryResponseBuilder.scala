// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.check.{GrpcCheck, GrpcResponse}
import com.maxoperf.gatling.grpc.request.CallDefinition

/**
 * See also [[StreamStartBuilder]]
 */
trait UnaryResponseBuilder[Self, Req, Res] extends CallDefinition[Self, Req, Res] {
  override type Wrap[T] = GrpcResponse[T]
  override type Check[T] = GrpcCheck[T]
}
