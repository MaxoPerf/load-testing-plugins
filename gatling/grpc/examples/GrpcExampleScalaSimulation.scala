import com.maxoperf.gatling.grpc.Predef._
import com.maxoperf.testkit.{EchoGrpc, EchoRequest}
import io.gatling.core.Predef._
import io.grpc.{Metadata, Status}

import scala.concurrent.duration._

/** All four call types against the echo service in echo.proto. Run with examples/run.sh. */
class GrpcExampleScalaSimulation extends Simulation {

  private val target = System.getProperty("target", "localhost:50051")

  private val UserHeader = Metadata.Key.of("x-user", Metadata.ASCII_STRING_MARSHALLER)

  private def request(message: String): EchoRequest =
    EchoRequest.newBuilder.setMessage(message).setCount(3).build()

  private val server = serverStream(EchoGrpc.getServerStreamMethod, "server")
  private val client = clientStream(EchoGrpc.getClientStreamMethod, "client")
  private val bidi = bidiStream(EchoGrpc.getBidiStreamMethod, "bidi")

  private val calls = scenario("grpc")
    .exec(
      rpc(EchoGrpc.getUnaryMethod)
        .payload(request("hi"))
        .header(UserHeader)("example")
        .deadline(5.seconds)
        .check(statusCode is Status.Code.OK)
        .extract(_.getMessage.some)(_ saveAs "reply")
    )
    // a custom sample name instead of /testkit.Echo/Unary
    .exec(grpc("greeting").rpc(EchoGrpc.getUnaryMethod).payload(request("hello")))
    .exec(server.start(request("stream")))
    .exec(server.reconciliate(waitFor = StreamEnd))
    .exec(client.connect)
    .exec(client.send(request("a")))
    .exec(client.send(request("b")))
    .exec(client.completeAndWait)
    .exec(bidi.connect)
    .exec(bidi.send(request("x")))
    .exec(bidi.complete(waitFor = StreamEnd))

  setUp(calls.inject(rampUsers(10).during(5.seconds)))
    .protocols(grpc(managedChannelBuilder(target).usePlaintext()))
    .assertions(global.failedRequests.count.is(0L))
}
