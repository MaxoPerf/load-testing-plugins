package com.maxoperf.gatling.grpc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Metadata;
import io.grpc.Status;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The private grpc members reached by reflection. A grpc upgrade must keep this green. */
class ReflectionsTest {

  @Test
  void privateMembersResolve() throws Throwable {
    assertEquals(Status.Code.UNAVAILABLE, Reflections.SHUTDOWN_NOW_STATUS.getCode());

    Metadata metadata = new Metadata();
    metadata.put(Metadata.Key.of("x-trace", Metadata.ASCII_STRING_MARSHALLER), "t1");

    assertArrayEquals("x-trace".getBytes(StandardCharsets.US_ASCII), Reflections.name(metadata, 0));
    assertArrayEquals("t1".getBytes(StandardCharsets.US_ASCII), Reflections.value(metadata, 0));
    assertTrue(Reflections.generatePrivateAttribute("a").endsWith("a"));
  }
}
