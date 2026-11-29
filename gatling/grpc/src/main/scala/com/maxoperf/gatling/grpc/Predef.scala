// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc

import com.maxoperf.gatling.grpc.check.{GrpcCheckSupport, StreamingCheckSupport}

object Predef extends GrpcDsl with GrpcCheckSupport with StreamingCheckSupport
