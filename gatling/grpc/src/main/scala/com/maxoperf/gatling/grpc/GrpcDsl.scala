// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc

import com.maxoperf.gatling.grpc.protocol.GrpcProtocol
import com.maxoperf.gatling.grpc.request.{BidiStream, ClientStream, Grpc, ServerStream, Unary}
import com.maxoperf.gatling.grpc.stream.StreamCall
import io.gatling.core.session._
import io.grpc.{MethodDescriptor, ManagedChannelBuilder => MCB}

import scala.reflect.ClassTag

trait GrpcDsl {
  // Better type inference for IntelliJ
  type ManagedChannelBuilder = MCB[T] forSome { type T <: MCB[T] }

  def managedChannelBuilder(target: String): ManagedChannelBuilder =
    MCB.forTarget(target).asInstanceOf[ManagedChannelBuilder].directExecutor()

  def managedChannelBuilder(name: String, port: Int): ManagedChannelBuilder =
    MCB.forAddress(name, port).asInstanceOf[ManagedChannelBuilder].directExecutor()

  def grpc(channelBuilder: MCB[_]): GrpcProtocol = GrpcProtocol(channelBuilder)

  /** A named request, e.g. `grpc("custom name").rpc(method)`. */
  def grpc(requestName: Expression[String]): Grpc = Grpc(requestName)

  /** A unary call whose sample is named after the method, e.g. `/package.Service/Method`. */
  def rpc[Req, Res](method: MethodDescriptor[Req, Res]): Unary[Req, Res] =
    named(method).rpc(method)

  def serverStream[Req, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): ServerStream[Req, Res] =
    named(method).serverStream(method, streamName)

  def bidiStream[Req: ClassTag, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): BidiStream[Req, Res] =
    named(method).bidiStream(method, streamName)

  def clientStream[Req: ClassTag, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): ClientStream[Req, Res] =
    named(method).clientStream(method, streamName)

  private def named(method: MethodDescriptor[_, _]): Grpc =
    Grpc(("/" + method.getFullMethodName).expressionSuccess)

  /**
   * Passed to `reconciliate` or `complete`: the virtual user waits until the stream ends.
   */
  def StreamEnd: StreamCall.WaitType = StreamCall.StreamEnd

  /**
   * Passed to `reconciliate` or `complete`: the virtual user waits until the next message
   * arrives or the stream ends.
   */
  def NextMessage: StreamCall.WaitType = StreamCall.NextMessage
}
