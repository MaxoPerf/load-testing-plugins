// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.request

import com.maxoperf.gatling.grpc.protocol.{ByteArrayMarshaller, EmptyMarshaller, GrpcProtocol}
import io.gatling.commons.validation.{SuccessWrapper, Validation}
import io.gatling.core.action.RequestAction
import io.gatling.core.session.Session
import io.gatling.core.structure.ScenarioContext
import io.gatling.core.util.NameGen
import io.grpc.{CallOptions, ClientCall, Metadata, MethodDescriptor}

abstract class Call[Req, Res](
  ctx: ScenarioContext,
  callAttributes: CallAttributes,
  method: MethodDescriptor[Req, Res]
) extends RequestAction with NameGen {

  private[this] val component: GrpcProtocol.GrpcComponent =
    ctx.protocolComponentsRegistry.components(GrpcProtocol.GrpcProtocolKey)

  private[this] val headerPairs = (callAttributes.reversedHeaders ++ component.reversedHeaders).reverse.toArray

  protected def resolveHeaders(session: Session): Validation[Metadata] = {
    val md = new Metadata()
    val size = headerPairs.length
    var i = 0
    while (i < size) {
      val failure = headerPairs(i).mutateMetadata(session, md)
      if (failure ne null) return failure
      i += 1
    }
    md.success
  }

  protected def callOptions(session: Session): Validation[CallOptions] =
    callAttributes.callOptions(session).map(callAttributes.withDeadline)

  protected def needParsed: Boolean
  protected def mayNeedDelayedParsing: Boolean

  // Responses nobody looks at are not parsed.
  protected val lazyParseMethod: MethodDescriptor[Req, Any] = {
    val withResponseMarshaller = if (needParsed) {
      method
    } else {
      val responseMarshaller = if (mayNeedDelayedParsing) ByteArrayMarshaller else EmptyMarshaller
      method.toBuilder(method.getRequestMarshaller, responseMarshaller).build()
    }

    withResponseMarshaller.asInstanceOf[MethodDescriptor[Req, Any]]
  }

  protected def newCall(session: Session, callOptions: CallOptions): ClientCall[Req, Any] =
    component.newCall(session, lazyParseMethod, callOptions)
}
