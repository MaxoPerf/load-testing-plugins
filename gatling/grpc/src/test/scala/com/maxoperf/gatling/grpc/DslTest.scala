package com.maxoperf.gatling.grpc

import com.maxoperf.gatling.grpc.Predef._
import com.maxoperf.gatling.grpc.javaapi.{GrpcDsl => Java}
import com.maxoperf.testkit.{EchoGrpc, EchoReply, EchoRequest}
import io.gatling.core.session.ExpressionSuccessWrapper
import io.grpc.{CallOptions, ManagedChannelBuilder => MCB, MethodDescriptor}
import org.junit.jupiter.api.Assertions.{assertEquals, assertThrows, assertTrue}
import org.junit.jupiter.api.Test

import java.io.{ByteArrayInputStream, InputStream}
import java.util.concurrent.TimeUnit.MILLISECONDS
import scala.concurrent.duration._

class DslTest {

  private val request = EchoRequest.getDefaultInstance.expressionSuccess

  private def remainingMillis(options: CallOptions): Long = options.getDeadline.timeRemaining(MILLISECONDS)

  @Test
  def defaultNameAndDeadline(): Unit = {
    val call = rpc(EchoGrpc.getUnaryMethod).payload(request)

    assertEquals("/testkit.Echo/Unary", call.requestName(null).toOption.get)
    val byDefault = remainingMillis(call.callAttributes.withDeadline(CallOptions.DEFAULT))
    assertTrue(byDefault > 55000 && byDefault <= 60000, s"$byDefault")

    val shorter = call.deadline(2.seconds).callAttributes
    val own = remainingMillis(shorter.withDeadline(CallOptions.DEFAULT))
    assertTrue(own > 0 && own <= 2000, s"$own")

    // a deadline in the user's call options wins
    val options = CallOptions.DEFAULT.withDeadlineAfter(30, java.util.concurrent.TimeUnit.SECONDS)
    val user = remainingMillis(shorter.withDeadline(options))
    assertTrue(user > 25000 && user <= 30000, s"$user")
  }

  @Test
  def wrongMethodTypeIsExplained(): Unit = {
    val error = assertThrows(
      classOf[IllegalArgumentException],
      () => { rpc(EchoGrpc.getServerStreamMethod); () }
    )

    assertEquals(
      "requirement failed: Expected UNARY, but got testkit.Echo/ServerStream with type SERVER_STREAMING. " +
        "You should use serverStream(...) for this method.",
      error.getMessage
    )
  }

  @Test
  def javaProtocolAndAnyMarshaller(): Unit = {
    val builder = MCB.forTarget("localhost:1").usePlaintext()
    val protocol = Java.grpc(builder).shareChannel().disableWarmUp().header("x-trace", "t1").protocol()
    assertTrue(protocol.toString.contains("x-trace"), protocol.toString)

    // a marshaller that does not name its message class accepts every object
    val bytes = new MethodDescriptor.Marshaller[String] {
      override def stream(value: String): InputStream = new ByteArrayInputStream(value.getBytes)
      override def parse(stream: InputStream): String = new String(stream.readAllBytes())
    }
    def method(kind: MethodDescriptor.MethodType) =
      MethodDescriptor.newBuilder(bytes, bytes).setType(kind).setFullMethodName("a.B/C").build()

    Java.bidiStream(method(MethodDescriptor.MethodType.BIDI_STREAMING), "b").connect()
    Java.clientStream(method(MethodDescriptor.MethodType.CLIENT_STREAMING), "c").connect()
    Java.bidiStream[EchoRequest, EchoReply](EchoGrpc.getBidiStreamMethod, "b").connect()
  }
}
