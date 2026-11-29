package it

import com.maxoperf.gatling.grpc.Predef._
import com.maxoperf.testkit.{EchoGrpc, EchoReply, EchoRequest}
import io.gatling.commons.validation.SuccessWrapper
import io.gatling.core.Predef._
import io.gatling.core.session.el._
import io.grpc.{CallOptions, Metadata, Status}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.TimeUnit
import scala.concurrent.duration._

/** The Scala DSL: all four call types, a custom request name, a shared channel and the checks. */
class GrpcScalaSimulation extends Simulation {

  private val port = Integer.getInteger("it.grpc.port").intValue

  private val Auth: Metadata.Key[String] = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
  private val Missing: Metadata.Key[String] = Metadata.Key.of("x-missing", Metadata.ASCII_STRING_MARSHALLER)

  private def request(message: String): EchoRequest = EchoRequest.newBuilder.setMessage(message).build()

  private val server = serverStream(EchoGrpc.getServerStreamMethod, "s")
  private val bidi = bidiStream(EchoGrpc.getBidiStreamMethod, "b")
  private val client = clientStream(EchoGrpc.getClientStreamMethod, "c")
  private val cancelled = bidiStream(EchoGrpc.getBidiStreamMethod, "x")
  private val cancelledClient = grpc("cancelled").clientStream(EchoGrpc.getClientStreamMethod, "y")
  private val cancelledServer = grpc("cancelled").serverStream(EchoGrpc.getServerStreamMethod, "z")

  private val scn = scenario("scala")
    .exec(session => session.set("token", "abc").set("expect", true))
    .exec(
      rpc(EchoGrpc.getUnaryMethod)
        .payload(request("hi"))
        .header(Auth)("Bearer #{token}")
        .deadline(5.seconds)
        .check(statusCode is Status.Code.OK)
        .extract(_.getMessage.some)(_ saveAs "unary")
        .extract(_.getAuth.some)(_ saveAs "auth")
    )
    .exec(
      grpc("custom").rpc(EchoGrpc.getUnaryMethod)
        .payload(request("custom"))
        .callOptions(CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS))
        .check(trailer(Missing).notExists)
        .checkIf("#{expect}".el[Boolean])(statusCode.find.not(Status.Code.NOT_FOUND))
        .checkIf((response: com.maxoperf.gatling.grpc.check.GrpcResponse[EchoReply], _: Session) =>
          response.status.isOk.success
        )(statusCode is Status.Code.OK)
    )
    .exec(
      server.start(EchoRequest.newBuilder.setMessage("s").setCount(3).build())
        .extract(_.getIndex.some)(_ saveAs "unused")
        .checkIf("#{expect}".el[Boolean])(extract((reply: EchoReply) => reply.getMessage.some).is("s"))
        .endCheck(statusCode is Status.Code.OK)
        .endCheckIf("#{expect}".el[Boolean])(trailer(Missing).count.is(0))
    )
    .exec(server.reconciliate(waitFor = NextMessage))
    .exec(server.reconciliate(waitFor = StreamEnd))
    .exec(bidi.connect.endCheckIf((_: com.maxoperf.gatling.grpc.check.GrpcResponse[Null], _: Session) =>
      true.success
    )(statusCode is Status.Code.OK))
    .exec(bidi.send(request("x")))
    .exec(bidi.reconciliate)
    .exec(bidi.complete(waitFor = StreamEnd))
    .exec(client.connect.extract(_.getMessage.some)(_ saveAs "client"))
    .exec(client.send(request("a")))
    .exec(client.send(request("b")))
    .exec(client.completeAndWait)
    // cancelled streams record nothing
    .exec(cancelled.connect)
    .exec(cancelled.send(request("x")))
    .exec(cancelled.cancelStream)
    .exec(cancelledClient.connect)
    .exec(cancelledClient.cancelStream)
    .exec(cancelledServer.start(EchoRequest.newBuilder.setCount(1).setDelayMs(2000).build()))
    .exec(cancelledServer.cancelStream)
    .exec { session =>
      val lines = Seq("unary", "auth", "client").map(key => s"$key=${session(key).as[String]}") ++
        Seq(s"failed=${session.isFailed}", s"streamsLeft=${Seq("s", "b", "c", "x", "y", "z").exists(session.contains)}")
      Files.write(
        Path.of(System.getProperty("it.out")),
        lines.mkString("", "\n", "\n").getBytes(UTF_8),
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND
      )
      session
    }

  setUp(scn.inject(atOnceUsers(1)))
    .protocols(grpc(managedChannelBuilder("localhost", port).usePlaintext()).shareChannel.disableWarmUp)
    .assertions(
      details("/testkit.Echo/Unary").successfulRequests.count.is(1L),
      details("custom").successfulRequests.count.is(1L),
      details("/testkit.Echo/ServerStream").successfulRequests.count.is(1L),
      details("/testkit.Echo/BidiStream").successfulRequests.count.is(1L),
      details("/testkit.Echo/ClientStream").successfulRequests.count.is(1L),
      global.allRequests.count.is(5L),
      global.failedRequests.count.is(0L)
    )
}
