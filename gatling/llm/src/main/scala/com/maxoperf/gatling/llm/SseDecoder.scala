package com.maxoperf.gatling.llm

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8

object SseDecoder {

  /** Limit of one line and of one event's data: a server cannot make the injector buffer without end. */
  val MaxBytes: Int = 1 << 20
}

/**
 * Incremental server-sent events decoder. Calls `onEvent(event, data)` once per complete event, with
 * empty data for one that only has an `event:` line. After `onOverflow` it reads nothing more.
 */
final class SseDecoder(onEvent: (String, String) => Unit, onOverflow: () => Unit) {
  private val line = new ByteArrayOutputStream
  private val data = new java.lang.StringBuilder
  private var event = ""
  private var hasData = false
  private var overflowed = false

  def feed(bytes: ByteBuffer): Unit =
    while (bytes.hasRemaining && !overflowed) {
      val b = bytes.get()
      if (b == '\n') endLine()
      else if (line.size < SseDecoder.MaxBytes) line.write(b.toInt)
      else overflow()
    }

  private def overflow(): Unit = {
    overflowed = true
    line.reset()
    data.setLength(0)
    onOverflow()
  }

  // Decoded only when the line is complete: a character may be split across buffers.
  private def endLine(): Unit = {
    val text = new String(line.toByteArray, UTF_8).stripSuffix("\r")
    line.reset()
    if (text.isEmpty) {
      val name = event
      val payload = data.toString
      val dispatch = hasData || name.nonEmpty
      event = ""
      data.setLength(0)
      hasData = false
      if (dispatch) onEvent(name, payload)
    } else {
      val colon = text.indexOf(':')
      val field = if (colon < 0) text else text.substring(0, colon)
      val value = if (colon < 0) "" else text.substring(colon + 1).stripPrefix(" ")
      if (field == "event") event = value
      else if (field == "data") {
        if (data.length + value.length >= SseDecoder.MaxBytes) overflow()
        else {
          if (hasData) data.append('\n')
          data.append(value)
          hasData = true
        }
      }
    }
  }
}
