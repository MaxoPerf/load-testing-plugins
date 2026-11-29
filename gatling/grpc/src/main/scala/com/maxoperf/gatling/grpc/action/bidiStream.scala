// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.check.GrpcResponse.GrpcStreamEnd
import com.maxoperf.gatling.grpc.check.StreamCheck
import com.maxoperf.gatling.grpc.request.CallAttributes
import com.maxoperf.gatling.grpc.stream.StreamCall.{WaitType, ensureNoStream}
import com.maxoperf.gatling.grpc.stream.{BidiStreamCall, ClientStreamer}
import io.gatling.commons.util.Clock
import io.gatling.commons.validation.Validation
import io.gatling.core.action.Action
import io.gatling.core.action.builder.ActionBuilder
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.stats.StatsEngine
import io.gatling.core.structure.ScenarioContext
import io.grpc.MethodDescriptor

import scala.reflect.ClassTag

case class BidiStreamStartActionBuilder[Req: ClassTag, Res](
  private[gatling] val requestName: Expression[String],
  private[gatling] val streamName: Expression[String],
  private[gatling] override val method: MethodDescriptor[Req, Res],
  private[gatling] override val callAttributes: CallAttributes = CallAttributes(),
  private[gatling] override val checks: List[StreamCheck[Res]] = Nil,
  private[gatling] override val endChecks: List[StreamCheck[GrpcStreamEnd]] = Nil
) extends StreamStartBuilder[BidiStreamStartActionBuilder[Req, Res], Req, Res] {

  override def build(ctx: ScenarioContext, next: Action): Action =
    new BidiStreamStartAction(this, ctx, next)

  override private[gatling] def withCallAttributes(callAttributes: CallAttributes): BidiStreamStartActionBuilder[Req, Res] =
    copy(callAttributes = callAttributes)

  override def check(checks: StreamCheck[Res]*): BidiStreamStartActionBuilder[Req, Res] =
    copy(checks = this.checks ::: checks.toList)
  override def endCheck(endChecks: StreamCheck[GrpcStreamEnd]*): BidiStreamStartActionBuilder[Req, Res] =
    copy(endChecks = this.endChecks ::: endChecks.toList)
}

class BidiStreamStartAction[Req: ClassTag, Res](
  builder: BidiStreamStartActionBuilder[Req, Res],
  ctx: ScenarioContext,
  override val next: Action
) extends StreamStartAction[Req, Res](ctx, builder) {
  override protected def callClass: Class[_] = classOf[BidiStreamCall[_, _]]

  private[this] val reqClass = implicitly[ClassTag[Req]].runtimeClass.asInstanceOf[Class[Req]]

  override def requestName: Expression[String] = builder.requestName
  override def sendRequest(session: Session): Validation[Unit] =
    for {
      name <- requestName(session)
      streamName <- builder.streamName(session)
      _ <- ensureNoStream(session, streamName, direction = "bidi")
      headers <- resolveHeaders(session)
      options <- callOptions(session)
    } yield {
      next ! session.set(streamName, new BidiStreamCall(
        requestName = name,
        streamName = streamName,
        newCall(session, options),
        headers,
        ctx,
        session,
        builder.checks,
        endChecks,
        reqClass
      ))
    }

  override def statsEngine: StatsEngine = ctx.coreComponents.statsEngine
  override def clock: Clock = ctx.coreComponents.clock
  override val name: String = genName("bidiStreamStart")
}

class StreamCompleteBuilder(requestName: Expression[String], streamName: Expression[String], waitFor: WaitType) extends ActionBuilder {
  override def build(ctx: ScenarioContext, next: Action): Action =
    new StreamMessageAction(requestName, streamName, ctx, next, baseName = "StreamComplete", direction = "bidi") {
      override def sendRequest(session: Session): Validation[Unit] =
        fetchCall(classOf[BidiStreamCall[_, _]], session)
          .flatMap(_.onClientCompleted(session, this.next, waitFor))
    }
}

class StreamSendBuilder[Req](
  requestName: Expression[String],
  streamName: Expression[String],
  req: Expression[Req],
  direction: String
) extends ActionBuilder {
  override def build(ctx: ScenarioContext, next: Action): Action =
    new StreamMessageAction(requestName, streamName, ctx, next, baseName = "StreamSend", direction = direction) {
      override def sendRequest(session: Session): Validation[Unit] =
        for {
          call <- fetchCall(classOf[ClientStreamer[Req]], session)
          payload <- req(session)
          _ <- call.onReq(payload)
        } yield {
          this.next ! session
        }
    }
}
