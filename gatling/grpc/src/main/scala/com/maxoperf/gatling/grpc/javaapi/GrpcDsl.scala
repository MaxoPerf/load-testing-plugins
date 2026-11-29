package com.maxoperf.gatling.grpc.javaapi

import com.maxoperf.gatling.grpc.{Predef => Scala}
import io.gatling.core.session.el._
import io.grpc.MethodDescriptor.ReflectableMarshaller
import io.grpc.{ManagedChannelBuilder, MethodDescriptor}

import scala.reflect.ClassTag

/**
 * The Java DSL: `import static com.maxoperf.gatling.grpc.javaapi.GrpcDsl.*;`
 *
 * One call or stream is one sample named `/package.Service/Method`. It fails unless the status is
 * `OK` (or the expected one). Session strings such as header values and stream names accept Gatling
 * EL.
 */
object GrpcDsl {

  /** The protocol. Channels run their callbacks directly (`directExecutor`). */
  def grpc(channelBuilder: ManagedChannelBuilder[_]): GrpcProtocolBuilder = {
    channelBuilder.directExecutor()
    new GrpcProtocolBuilder(Scala.grpc(channelBuilder))
  }

  def rpc[Req, Res](method: MethodDescriptor[Req, Res]): Rpc[Req, Res] =
    new Rpc(Scala.rpc(method))

  def serverStream[Req, Res](method: MethodDescriptor[Req, Res], streamName: String): ServerStreamDsl[Req, Res] =
    new ServerStreamDsl(Scala.serverStream(method, streamName.el[String]))

  def bidiStream[Req, Res](method: MethodDescriptor[Req, Res], streamName: String): BidiStreamDsl[Req, Res] =
    new BidiStreamDsl(Scala.bidiStream(method, streamName.el[String])(requestClass(method)))

  def clientStream[Req, Res](method: MethodDescriptor[Req, Res], streamName: String): ClientStreamDsl[Req, Res] =
    new ClientStreamDsl(Scala.clientStream(method, streamName.el[String])(requestClass(method)))

  // generated stubs know their message class; any other marshaller accepts every object
  private def requestClass[Req](method: MethodDescriptor[Req, _]): ClassTag[Req] = {
    val clazz: Class[_] = method.getRequestMarshaller match {
      case reflectable: ReflectableMarshaller[_] => reflectable.getMessageClass
      case _                                     => classOf[Object]
    }
    ClassTag(clazz)
  }
}
