package it

import com.maxoperf.gatling.grpc.Predef._
import com.maxoperf.gatling.grpc.check.GrpcResponse
import com.maxoperf.testkit.{EchoGrpc, EchoReply, EchoRequest}
import io.gatling.commons.validation.SuccessWrapper
import io.gatling.core.Predef._
import io.gatling.core.session.el._
import io.grpc.Status

import scala.concurrent.duration._

/** Cases selected with -Dit.case: conditional status checks, and waiting for a message no check reads. */
class GrpcScalaRegressionSimulation extends Simulation {

  private val port = Integer.getInteger("it.grpc.port").intValue

  private val fail = EchoRequest.newBuilder.setFailCode(5).build()
  private val ok = EchoRequest.newBuilder.setMessage("ok").build()
  private val notFound = Status.Code.NOT_FOUND

  private val server = serverStream(EchoGrpc.getServerStreamMethod, "s")
  private val client = clientStream(EchoGrpc.getClientStreamMethod, "c")
  private val bidi = bidiStream(EchoGrpc.getBidiStreamMethod, "b")

  private def unary(request: EchoRequest) = rpc(EchoGrpc.getUnaryMethod).payload(request)

  private def conditional = {
    val scn = scenario("conditional")
      .exec(_.set("yes", true).set("no", false))
      .group("falseCondition")(exec(unary(fail).checkIf("#{no}".el[Boolean])(statusCode is notFound)))
      .group("falseFunction")(exec(unary(fail)
        .checkIf((_: GrpcResponse[EchoReply], _: Session) => false.success)(statusCode is notFound)))
      .group("falseValue")(exec(unary(fail)
        .checkIf((_: GrpcResponse[EchoReply], _: Session) => false.success)(
          extract((reply: EchoReply) => reply.getMessage.some).is("x"))))
      .group("trueExpected")(exec(unary(fail).checkIf("#{yes}".el[Boolean])(statusCode is notFound)))
      .group("falseOk")(exec(unary(ok).checkIf("#{no}".el[Boolean])(statusCode is notFound)))
      .group("client")(
        exec(client.connect.checkIf("#{no}".el[Boolean])(statusCode is notFound))
          .exec(client.send(fail))
          .exec(client.completeAndWait))
      .group("server")(
        exec(server.start(fail).endCheckIf("#{no}".el[Boolean])(statusCode is notFound))
          .exec(server.reconciliate(waitFor = StreamEnd)))
      .group("serverExpected")(
        exec(server.start(fail).endCheckIf("#{yes}".el[Boolean])(statusCode is notFound))
          .exec(server.reconciliate(waitFor = StreamEnd)))

    def failed(group: String, method: String) =
      details(group / ("/testkit.Echo/" + method)).failedRequests.count.is(1L)
    def passed(group: String, method: String) =
      details(group / ("/testkit.Echo/" + method)).successfulRequests.count.is(1L)

    setUp(scn.inject(atOnceUsers(1)))
      .assertions(
        failed("falseCondition", "Unary"),
        failed("falseFunction", "Unary"),
        failed("falseValue", "Unary"),
        passed("trueExpected", "Unary"),
        passed("falseOk", "Unary"),
        failed("client", "ClientStream"),
        failed("server", "ServerStream"),
        passed("serverExpected", "ServerStream"),
        global.allRequests.count.is(8L)
      )
  }

  /** No check reads a message. The stream stays open, so only the message can end the wait. */
  private def nextMessage = {
    val scn = scenario("next")
      .exec(bidi.connect.deadline(5.seconds))
      .exec(bidi.send(EchoRequest.newBuilder.setMessage("x").setDelayMs(500).build()))
      .exec(bidi.reconciliate(waitFor = NextMessage))
      .exec(bidi.complete(waitFor = StreamEnd))

    setUp(scn.inject(atOnceUsers(1)))
      .assertions(
        global.successfulRequests.count.is(1L),
        global.failedRequests.count.is(0L)
      )
  }

  (System.getProperty("it.case") match {
    case "conditional" => conditional
    case "next"        => nextMessage
  }).protocols(grpc(managedChannelBuilder("localhost", port).usePlaintext()).shareChannel.disableWarmUp)
}
