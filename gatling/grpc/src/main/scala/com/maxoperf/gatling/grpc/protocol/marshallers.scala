// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.protocol

import io.grpc.MethodDescriptor.Marshaller

import java.io.{ByteArrayInputStream, InputStream}

private[gatling] object EmptyMarshaller extends Marshaller[Unit] {
  override def stream(value: Unit): InputStream = new ByteArrayInputStream(Array.emptyByteArray)
  override def parse(stream: InputStream): Unit = {}
}

private[gatling] object ByteArrayMarshaller extends Marshaller[Array[Byte]] {
  override def stream(value: Array[Byte]): InputStream = new ByteArrayInputStream(value)
  override def parse(stream: InputStream): Array[Byte] = stream.readAllBytes()
}
