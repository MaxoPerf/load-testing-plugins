// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.protocol

import com.maxoperf.gatling.grpc.HeaderPair
import com.maxoperf.gatling.grpc.Reflections.generatePrivateAttribute
import com.typesafe.scalalogging.StrictLogging
import io.gatling.commons.util.Throwables._
import io.gatling.core.CoreComponents
import io.gatling.core.config.GatlingConfiguration
import io.gatling.core.protocol.{Protocol, ProtocolComponents, ProtocolKey}
import io.gatling.core.session.{Expression, Session}
import io.grpc._
import io.grpc.stub.ClientCalls

import java.util.concurrent.TimeUnit
import scala.util.control.NonFatal

object GrpcProtocol extends StrictLogging {
  private val ChannelAttributeName: String = generatePrivateAttribute("grpc.channel")

  /** The warm-up call must never hang the start of a test. */
  private final val WarmUpDeadlineSeconds = 5L

  private[this] var warmedUp = false

  class GrpcComponent(
    channelBuilder: ManagedChannelBuilder[_],
    shareChannel: Boolean,
    warmUp: Boolean,
    private[gatling] val reversedHeaders: List[HeaderPair[_]]
  ) extends ProtocolComponents {

    private[this] val sharedChannel: ManagedChannel = if (shareChannel) channelBuilder.build() else null

    if (warmUp && !warmedUp) doWarmUp()

    private def doWarmUp(): Unit = {
      val method = MethodDescriptor
        .newBuilder[Unit, Unit]()
        .setFullMethodName("grpc.health.v1.Health/Check")
        .setType(MethodDescriptor.MethodType.UNARY)
        .setRequestMarshaller(EmptyMarshaller)
        .setResponseMarshaller(EmptyMarshaller)
        .build()
      logger.debug(s"Making warm up call with method ${method.getFullMethodName}")
      var channel: ManagedChannel = null
      try {
        channel = if (shareChannel) sharedChannel else channelBuilder.build()
        val options = CallOptions.DEFAULT.withDeadlineAfter(WarmUpDeadlineSeconds, TimeUnit.SECONDS)
        ClientCalls.blockingUnaryCall(channel.newCall(method, options), ())
        warmedUp = true
        logger.debug("Warm up request successful")
      } catch {
        case NonFatal(e) => logger.debug(s"Couldn't execute warm up request: ${e.rootMessage}")
      } finally {
        if (!shareChannel && (channel ne null)) channel.shutdownNow()
      }
    }

    private[gatling] def newCall[Req, Res](
      session: Session,
      method: MethodDescriptor[Req, Res],
      callOptions: CallOptions
    ): ClientCall[Req, Res] = {
      val channel =
        if (shareChannel) sharedChannel
        else
          session.attributes.get(ChannelAttributeName) match {
            case Some(mc: ManagedChannel) => mc
            case _                        =>
              throw new IllegalStateException(
                "No gRPC channel for this virtual user. Is the grpc protocol set with .protocols(...)?"
              )
          }
      channel.newCall(method, callOptions)
    }

    override val onStart: Session => Session =
      if (shareChannel) Session.Identity
      else session => session.set(ChannelAttributeName, channelBuilder.build())

    override val onExit: Session => Unit = { session =>
      session.attributes.get(ChannelAttributeName).foreach {
        case channel: ManagedChannel => channel.shutdownNow()
        case _                       =>
      }
    }
  }

  val GrpcProtocolKey: ProtocolKey[GrpcProtocol, GrpcComponent] = new ProtocolKey[GrpcProtocol, GrpcComponent] {
    override def protocolClass: Class[Protocol] = classOf[GrpcProtocol].asInstanceOf[Class[Protocol]]

    override def defaultProtocolValue(configuration: GatlingConfiguration): GrpcProtocol =
      throw new UnsupportedOperationException("The grpc protocol is missing: add .protocols(grpc(...)) to setUp")

    override def newComponents(coreComponents: CoreComponents): GrpcProtocol => GrpcComponent =
      _.createComponents()
  }
}

/**
 * @param channelBuilder how to build channels; plaintext, TLS and mTLS are configured here
 */
case class GrpcProtocol(
  private val channelBuilder: ManagedChannelBuilder[_],
  private val _shareChannel: Boolean = false,
  private val warmUp: Boolean = true,
  private val reversedHeaders: List[HeaderPair[_]] = Nil
) extends Protocol {

  /** One channel for all virtual users instead of one per virtual user. */
  def shareChannel: GrpcProtocol = copy(_shareChannel = true)

  def disableWarmUp: GrpcProtocol = copy(warmUp = false)

  /** Metadata sent with every call. */
  def header[T](key: Metadata.Key[T], optional: Boolean = false)(value: Expression[T]): GrpcProtocol =
    copy(reversedHeaders = HeaderPair(key, value, optional) :: reversedHeaders)

  private[gatling] def createComponents(): GrpcProtocol.GrpcComponent =
    new GrpcProtocol.GrpcComponent(channelBuilder, _shareChannel, warmUp, reversedHeaders)
}
