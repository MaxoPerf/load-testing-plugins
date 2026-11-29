package com.maxoperf.gatling.grpc

import com.maxoperf.gatling.grpc.Predef._
import com.maxoperf.gatling.grpc.check.{GrpcCheck, GrpcResponse, StatusExtract, StreamCheck}
import io.gatling.commons.validation.{Failure, Success, SuccessWrapper}
import io.gatling.core.session.ExpressionSuccessWrapper
import io.grpc.{Metadata, Status}
import org.junit.jupiter.api.Assertions.{assertEquals, assertTrue}
import org.junit.jupiter.api.Test

class ChecksTest {

  private val Reason: Metadata.Key[String] = Metadata.Key.of("x-reason", Metadata.ASCII_STRING_MARSHALLER)

  private def response(status: Status, reasons: String*): GrpcResponse[String] = {
    val trailers = new Metadata()
    reasons.foreach(trailers.put(Reason, _))
    new GrpcResponse(if (status.isOk) "body" else null, status, trailers)
  }

  private def run(check: GrpcCheck[String], on: GrpcResponse[String]) =
    check.check(on, null, new java.util.HashMap[Any, Any]())

  private def passes(check: GrpcCheck[String], on: GrpcResponse[String]): Boolean =
    run(check, on) match {
      case Success(_) => true
      case _          => false
    }

  private def message(check: GrpcCheck[String], on: GrpcResponse[String]): String =
    run(check, on) match {
      case Failure(m) => m
      case other      => throw new AssertionError(s"passed: $other")
    }

  @Test
  def statusChecks(): Unit = {
    val isOk: GrpcCheck[String] = statusCode.find.is(Status.Code.OK.expressionSuccess).build(StatusExtract.Materializer)
    val description: GrpcCheck[String] =
      statusDescription.find.is("gone".expressionSuccess).build(StatusExtract.Materializer)

    assertTrue(passes(isOk, response(Status.OK)))
    assertTrue(message(isOk, response(Status.NOT_FOUND)).contains("NOT_FOUND"))
    assertTrue(passes(description, response(Status.NOT_FOUND.withDescription("gone"))))
  }

  @Test
  def trailerChecks(): Unit = {
    val first: GrpcCheck[String] = trailer(Reason).find.is("a".expressionSuccess)
    val second: GrpcCheck[String] = trailer(Reason).find(1).is("b".expressionSuccess)
    val third: GrpcCheck[String] = trailer(Reason).find(2).exists
    val all: GrpcCheck[String] = trailer(Reason).findAll.is(Seq("a", "b").expressionSuccess)
    val two: GrpcCheck[String] = trailer(Reason).count.is(2.expressionSuccess)
    val none: GrpcCheck[String] = trailer(Reason).count.is(0.expressionSuccess)
    val both = response(Status.OK, "a", "b")

    Seq(first, second, all, two).foreach(check => assertTrue(passes(check, both)))
    assertTrue(message(third, both).contains("trailer"))
    assertTrue(passes(none, response(Status.OK)))
  }

  @Test
  def extractChecks(): Unit = {
    val length: GrpcCheck[String] = extract((body: String) => Some(body.length).success).find.is(4.expressionSuccess)

    assertTrue(passes(length, response(Status.OK)))
    // a failed call has no body to check: the message says why
    assertTrue(message(length, response(Status.NOT_FOUND.withDescription("gone"))).contains("NOT_FOUND: gone"))
    assertTrue(message(length, response(Status.ABORTED)).contains("ABORTED"))
  }

  @Test
  def conditionsKeepOrWidenScope(): Unit = {
    val value: StreamCheck[String] = extract((body: String) => Some(body).success).find.exists
    val end = StatusExtract.DefaultStreamCheck

    assertTrue(value.checkIf((_: String, _) => true.success).scope.checksValue)
    assertTrue(value.checkIf(true.expressionSuccess).scope.checksValue)
    assertTrue(end.checkIf((_: GrpcResponse[Null], _) => true.success).scope.checksStatus)
    assertEquals(false, end.checkIf((_: GrpcResponse[Null], _) => true.success).scope.checksValue)
    assertTrue(StatusExtract.DefaultCheck.checkIf((_: GrpcResponse[Any], _) => true.success).scope.checksValue)
  }
}
