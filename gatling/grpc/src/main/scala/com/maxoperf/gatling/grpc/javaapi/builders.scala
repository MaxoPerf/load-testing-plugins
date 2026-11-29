package com.maxoperf.gatling.grpc.javaapi

import com.maxoperf.gatling.grpc.action._
import com.maxoperf.gatling.grpc.check.{GrpcCheck, ResponseMaterializers, StatusExtract, StreamCheck}
import com.maxoperf.gatling.grpc.ext.ResponseExtract
import com.maxoperf.gatling.grpc.protocol.GrpcProtocol
import com.maxoperf.gatling.grpc.request._
import com.maxoperf.gatling.grpc.{Predef => Scala}
import io.gatling.commons.validation.{FailureWrapper, SuccessWrapper, Validation, safely}
import io.gatling.core.action.builder.{ActionBuilder => ScalaActionBuilder}
import io.gatling.core.check.{Check, CheckResult}
import io.gatling.core.session.el._
import io.gatling.core.session.{Expression, ExpressionSuccessWrapper, Session => ScalaSession}
import io.gatling.javaapi.core.{ActionBuilder, ProtocolBuilder, Session}
import io.grpc.{Metadata, Status}

import java.time.Duration
import java.util.function.{Function => JFunction, Predicate}
import scala.concurrent.duration._

private[javaapi] object Convert {
  def asciiKey(name: String): Metadata.Key[String] = Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER)

  def expression[T](function: JFunction[Session, T]): Expression[T] =
    session => safely()(function.apply(new Session(session)).success)

  def action(builder: ScalaActionBuilder): ActionBuilder = new ActionBuilder {
    override def asScala(): ScalaActionBuilder = builder
  }
}

final class GrpcProtocolBuilder(underlying: GrpcProtocol) extends ProtocolBuilder {
  /** One channel for all virtual users instead of one per virtual user. */
  def shareChannel(): GrpcProtocolBuilder = new GrpcProtocolBuilder(underlying.shareChannel)

  def disableWarmUp(): GrpcProtocolBuilder = new GrpcProtocolBuilder(underlying.disableWarmUp)

  /** Metadata sent with every call. */
  def header(name: String, value: String): GrpcProtocolBuilder =
    new GrpcProtocolBuilder(underlying.header(Convert.asciiKey(name))(value.el[String]))

  override def protocol(): GrpcProtocol = underlying
}

/** Options every call has. */
abstract class JavaCall[Self, B <: CallDefinition[B, Req, Res], Req, Res](protected val underlying: B)
    extends ActionBuilder {

  protected def wrap(builder: B): Self

  def header(name: String, value: String): Self =
    wrap(underlying.header(Convert.asciiKey(name))(value.el[String]))

  /** Time allowed for the whole call, counted from its start. Default 60 seconds. */
  def deadline(duration: Duration): Self =
    wrap(underlying.deadline(duration.toNanos.nanos))

  override def asScala(): ScalaActionBuilder = underlying
}

/** Calls with one response: unary and client streaming. */
abstract class JavaResponseCall[Self, B <: UnaryResponseBuilder[B, Req, Res], Req, Res](builder: B)
    extends JavaCall[Self, B, Req, Res](builder) {

  /** The sample is OK only for this status (by default `OK`). */
  def expectStatus(code: Status.Code): Self =
    wrap(underlying.check(
      StatusExtract.StatusCode.find.is(code.expressionSuccess).build(StatusExtract.Materializer)
    ))

  /** Saves a value of the response into the session; fails the sample if it is null. */
  def saveAs[X](key: String, extractor: JFunction[Res, X]): Self =
    wrap(underlying.check(
      ResponseExtract
        .extract[Res, X](response => Option(extractor.apply(response)).success, "grpcResponse")
        .find
        .exists
        .saveAs(key)
        .build(ResponseMaterializers.materializer[Res])
    ))
}

/** Server and bidi streams. */
abstract class JavaStreamStart[Self, B <: StreamStartBuilder[B, Req, Res], Req, Res](builder: B)
    extends JavaCall[Self, B, Req, Res](builder) {

  /** The sample is OK only if the stream ends with this status (by default `OK`). */
  def expectStatus(code: Status.Code): Self =
    wrap(underlying.endCheck(
      StatusExtract.StatusCode.find.is(code.expressionSuccess).build(StatusExtract.StreamMaterializer)
    ))

  /** Checks every message of the stream; a false result fails the stream's sample. */
  def checkMessage(ok: Predicate[Res], failureMessage: String): Self =
    wrap(underlying.check(StreamCheck(new MessageCheck(ok, failureMessage), GrpcCheck.Value)))
}

/** A Gatling check, so that the sample's message is the user's and nothing else. */
private[javaapi] final class MessageCheck[R](ok: Predicate[R], failureMessage: String) extends Check[R] {
  override def check(
    response: R,
    session: ScalaSession,
    cache: java.util.Map[Any, Any]
  ): Validation[CheckResult] =
    safely()(if (ok.test(response)) CheckResult.NoopCheckResultSuccess else failureMessage.failure)

  // not offered by the Java DSL
  override def checkIf(condition: Expression[Boolean]): Check[R] = throw new UnsupportedOperationException
  override def checkIf(condition: (R, ScalaSession) => Validation[Boolean]): Check[R] =
    throw new UnsupportedOperationException
}

final class Rpc[Req, Res](unary: Unary[Req, Res]) {
  def payload(request: JFunction[Session, Req]): UnaryAction[Req, Res] =
    new UnaryAction(unary.payload(Convert.expression(request)))
}

final class UnaryAction[Req, Res](builder: GrpcCallActionBuilder[Req, Res])
    extends JavaResponseCall[UnaryAction[Req, Res], GrpcCallActionBuilder[Req, Res], Req, Res](builder) {
  override protected def wrap(next: GrpcCallActionBuilder[Req, Res]): UnaryAction[Req, Res] =
    new UnaryAction(next)
}

final class ServerStreamDsl[Req, Res](stream: ServerStream[Req, Res]) {
  def start(request: JFunction[Session, Req]): ServerStreamStart[Req, Res] =
    new ServerStreamStart(stream.start(Convert.expression(request)))

  /** Waits for the end of the stream. */
  def awaitEnd(): ActionBuilder = Convert.action(stream.reconciliate(Scala.StreamEnd))
}

final class ServerStreamStart[Req, Res](builder: ServerStreamStartActionBuilder[Req, Res])
    extends JavaStreamStart[ServerStreamStart[Req, Res], ServerStreamStartActionBuilder[Req, Res], Req, Res](builder) {
  override protected def wrap(next: ServerStreamStartActionBuilder[Req, Res]): ServerStreamStart[Req, Res] =
    new ServerStreamStart(next)
}

final class BidiStreamDsl[Req, Res](stream: BidiStream[Req, Res]) {
  def connect(): BidiStreamConnect[Req, Res] = new BidiStreamConnect(stream.connect)

  def send(request: JFunction[Session, Req]): ActionBuilder =
    Convert.action(stream.send(Convert.expression(request)))

  /** Half-closes the stream and waits for its end. */
  def completeAndAwaitEnd(): ActionBuilder = Convert.action(stream.complete(Scala.StreamEnd))
}

final class BidiStreamConnect[Req, Res](builder: BidiStreamStartActionBuilder[Req, Res])
    extends JavaStreamStart[BidiStreamConnect[Req, Res], BidiStreamStartActionBuilder[Req, Res], Req, Res](builder) {
  override protected def wrap(next: BidiStreamStartActionBuilder[Req, Res]): BidiStreamConnect[Req, Res] =
    new BidiStreamConnect(next)
}

final class ClientStreamDsl[Req, Res](stream: ClientStream[Req, Res]) {
  def connect(): ClientStreamConnect[Req, Res] = new ClientStreamConnect(stream.connect)

  def send(request: JFunction[Session, Req]): ActionBuilder =
    Convert.action(stream.send(Convert.expression(request)))

  /** Half-closes the stream and waits for the response. */
  def completeAndWait(): ActionBuilder = Convert.action(stream.completeAndWait)
}

final class ClientStreamConnect[Req, Res](builder: ClientStreamStartActionBuilder[Req, Res])
    extends JavaResponseCall[ClientStreamConnect[Req, Res], ClientStreamStartActionBuilder[Req, Res], Req, Res](builder) {
  override protected def wrap(next: ClientStreamStartActionBuilder[Req, Res]): ClientStreamConnect[Req, Res] =
    new ClientStreamConnect(next)
}
