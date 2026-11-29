// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
// asyncUnaryRequestCall is adapted from grpc-java (Apache-2.0), Copyright The gRPC Authors.
package com.maxoperf.gatling.grpc

import io.grpc.{ClientCall, Metadata}

object ClientCalls {
  /**
   * Adapted from [[io.grpc.stub.ClientCalls.asyncUnaryRequestCall]]
   */
  def asyncUnaryRequestCall[ReqT, RespT](
    call: ClientCall[ReqT, RespT],
    headers: Metadata,
    req: ReqT,
    responseListener: ClientCall.Listener[RespT],
    streamingResponse: Boolean
  ): Unit = {
    call.start(responseListener, headers)
    if (streamingResponse) {
      call.request(1)
    } else {
      // Initially ask for two responses from flow-control so that if a misbehaving server sends
      // more than one responses, we can catch it and fail it in the listener.
      call.request(2)
    }

    try {
      call.sendMessage(req)
      call.halfClose()
    } catch {
      case e: RuntimeException =>
        throw Reflections.cancelThrow(call, e)
      case e: Error =>
        throw Reflections.cancelThrow(call, e)
    }
  }
}
