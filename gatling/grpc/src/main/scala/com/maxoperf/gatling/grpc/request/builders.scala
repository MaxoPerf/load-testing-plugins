// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.request

import com.maxoperf.gatling.grpc.action._
import com.maxoperf.gatling.grpc.stream.StreamCall._
import com.maxoperf.gatling.grpc.util.checkMethodDescriptor
import io.gatling.core.action.builder.ActionBuilder
import io.gatling.core.session.Expression
import io.grpc.MethodDescriptor

import scala.reflect.ClassTag

case class Grpc private[gatling](requestName: Expression[String]) {
  def rpc[Req, Res](method: MethodDescriptor[Req, Res]): Unary[Req, Res] =
    new Unary(requestName, method)

  def serverStream[Req, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): ServerStream[Req, Res] =
    ServerStream(requestName, method, streamName)

  def bidiStream[Req: ClassTag, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): BidiStream[Req, Res] =
    BidiStream(requestName, method, streamName)

  def clientStream[Req: ClassTag, Res](method: MethodDescriptor[Req, Res], streamName: Expression[String]): ClientStream[Req, Res] =
    ClientStream(requestName, method, streamName)
}

class Unary[Req, Res] private[gatling](requestName: Expression[String], method: MethodDescriptor[Req, Res]) {
  checkMethodDescriptor(method, expected = MethodDescriptor.MethodType.UNARY)

  def payload(req: Expression[Req]): GrpcCallActionBuilder[Req, Res] =
    GrpcCallActionBuilder(requestName, method, req)
}

/** Server and bidi streams: the virtual user goes on while messages arrive. */
sealed abstract class ListeningStream private[gatling] {
  val requestName: Expression[String]
  val streamName: Expression[String]
  def direction: String

  /** Cancels the stream. A cancelled stream records no sample. */
  def cancelStream = new StreamCancelBuilder(requestName, streamName, direction)

  /**
   * Rejoins the virtual user and the stream. A stream that has ended is removed from the session
   * and, if it failed, marks the virtual user as failed.
   *
   * @param waitFor `NextMessage` or `StreamEnd` to wait before going on; by default no wait
   */
  def reconciliate(waitFor: WaitType = NoWait): ActionBuilder =
    new StreamReconciliateBuilder(requestName, streamName, direction, waitFor)

  // Keep the nice looking no-parenthesis call syntax
  def reconciliate: ActionBuilder = reconciliate()
}

case class ServerStream[Req, Res] private[gatling](
  requestName: Expression[String],
  method: MethodDescriptor[Req, Res],
  streamName: Expression[String]
) extends ListeningStream {
  checkMethodDescriptor(method, expected = MethodDescriptor.MethodType.SERVER_STREAMING)

  override def direction: String = "server"

  def start(req: Expression[Req]): ServerStreamStartActionBuilder[Req, Res] =
    ServerStreamStartActionBuilder(requestName, streamName, method, req)
}

case class BidiStream[Req: ClassTag, Res] private[gatling](
  requestName: Expression[String],
  method: MethodDescriptor[Req, Res],
  streamName: Expression[String]
) extends ListeningStream {
  checkMethodDescriptor(method, expected = MethodDescriptor.MethodType.BIDI_STREAMING)

  override def direction: String = "bidi"

  def connect: BidiStreamStartActionBuilder[Req, Res] =
    BidiStreamStartActionBuilder(requestName, streamName, method)

  def send(req: Expression[Req]): ActionBuilder = new StreamSendBuilder(requestName, streamName, req, direction)

  /** Half-closes the stream, then rejoins it as `reconciliate` does. */
  def complete(waitFor: WaitType = NoWait): ActionBuilder = new StreamCompleteBuilder(requestName, streamName, waitFor)

  // Keep the nice looking no-parenthesis call syntax
  def complete: ActionBuilder = complete()
}

case class ClientStream[Req: ClassTag, Res] private[gatling](
  requestName: Expression[String],
  method: MethodDescriptor[Req, Res],
  streamName: Expression[String]
) {
  checkMethodDescriptor(method, expected = MethodDescriptor.MethodType.CLIENT_STREAMING)
  private def direction: String = "client"

  def connect: ClientStreamStartActionBuilder[Req, Res] =
    ClientStreamStartActionBuilder(requestName, streamName, method)

  def send(req: Expression[Req]): ActionBuilder = new StreamSendBuilder(requestName, streamName, req, direction)

  /** Cancels the stream. A cancelled stream records no sample. */
  def cancelStream = new StreamCancelBuilder(requestName, streamName, direction)

  /** Half-closes the stream and waits for the response. */
  def completeAndWait: ActionBuilder = new ClientStreamCompletionBuilder(requestName, streamName)
}
