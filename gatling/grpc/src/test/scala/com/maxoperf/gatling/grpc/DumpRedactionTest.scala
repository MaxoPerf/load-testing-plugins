package com.maxoperf.gatling.grpc

import com.maxoperf.gatling.grpc.util.GrpcStringBuilder
import io.grpc.{Metadata, Status}
import org.junit.jupiter.api.Assertions.{assertEquals, assertFalse, assertTrue}
import org.junit.jupiter.api.Test

class DumpRedactionTest {

  private def put(metadata: Metadata, name: String, value: String): Unit =
    metadata.put(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER), value)

  private def putBytes(metadata: Metadata, name: String, value: String): Unit =
    metadata.put(Metadata.Key.of(name, Metadata.BINARY_BYTE_MARSHALLER), value.getBytes)

  @Test
  def credentialHeadersRedacted(): Unit = {
    val metadata = new Metadata()
    Seq("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key")
      .foreach(put(metadata, _, "s3cret"))
    Seq("x-auth-token", "x-client-secret", "api-key", "x-goog-api-key", "apikey", "x-amz-security-token")
      .foreach(put(metadata, _, "s3cret"))
    putBytes(metadata, "x-auth-token-bin", "s3cret")
    putBytes(metadata, "x-shape-bin", "round")
    put(metadata, "x-trace", "t1")

    val request = new java.lang.StringBuilder().appendRequest("payload", metadata).toString
    val response = new java.lang.StringBuilder()
      .appendResponse("body-text", Status.OK.withDescription("fine"), metadata)
      .toString

    for (dump <- Seq(request, response)) {
      assertFalse(dump.contains("s3cret"), dump)
      assertFalse(dump.contains("czNjcmV0"), dump) // base64
      assertEquals(12, dump.split("<redacted>", -1).length - 1, dump)
      assertTrue(dump.contains("x-trace: t1"), dump)
      assertTrue(dump.contains("x-shape-bin: cm91bmQ"), dump)
    }
    assertTrue(response.contains("description: fine"), response)
    assertTrue(response.contains("body-text"), response)
  }

  @Test
  def failureDetailsAndFailureMessage(): Unit = {
    val status = Status.NOT_FOUND.withCause(new RuntimeException("boom"))
    val dump = new java.lang.StringBuilder().appendResponse("hidden", status, new Metadata()).toString

    assertTrue(dump.contains("cause: java.lang.RuntimeException: boom"), dump)
    assertFalse(dump.contains("hidden"), dump)
    assertEquals(Some("NOT_FOUND: no luck"), util.failureMessage(status, Some("no luck")))
    assertEquals(Some("NOT_FOUND: gone"), util.failureMessage(status, Some("NOT_FOUND: gone")))
    assertEquals(None, util.failureMessage(status, None))
  }
}
