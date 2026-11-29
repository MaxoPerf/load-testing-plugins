package com.maxoperf.gatling.llm

import com.fasterxml.jackson.databind.{DeserializationFeature, JsonNode, ObjectMapper}
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit.NANOSECONDS
import scala.util.control.NonFatal

/** The outcome of one call. A failed one has only status, errorCode, durationMs (and content). */
final case class LlmResult(
    status: Int,
    errorCode: Option[String],
    durationMs: Long,
    ttftMs: Option[Long] = None,
    inputTokens: Option[Long] = None,
    outputTokens: Option[Long] = None,
    interTokenLatencyMs: Option[Double] = None,
    outputTokensPerSecond: Option[Double] = None,
    content: String = ""
) {
  def ok: Boolean = errorCode.isEmpty
}

object LlmStream {
  private[llm] val mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
}

/**
 * Provider rules for one response body. Not thread safe. Token counts are never estimated. Without
 * `keepContent` the response text is not held, and `content` of the result is empty.
 */
final class LlmStream(provider: String, keepContent: Boolean) {
  def this(provider: String) = this(provider, true)

  private val anthropic = provider == "anthropic"
  private val content = new java.lang.StringBuilder
  private val decoder = new SseDecoder(onEvent, () => failed = true)
  private var now = 0L
  private var firstToken = 0L
  private var lastToken = 0L
  private var tokenEvents = 0
  private var inputTokens: Option[Long] = None
  private var outputTokens: Option[Long] = None
  private var ended = false
  private var failed = false

  /** True once the end marker or an error was read; later events are ignored. */
  def done: Boolean = ended || failed

  def feed(bytes: ByteBuffer, nowNanos: Long): Unit = {
    now = nowNanos
    decoder.feed(bytes)
  }

  private def onEvent(event: String, data: String): Unit =
    if (!done) {
      if (event == "error") failed = true
      else if (anthropic && event == "message_stop") ended = true
      else if (data.trim.isEmpty) () // keepalive
      else if (!anthropic && data == "[DONE]") ended = true
      else
        try {
          val json = LlmStream.mapper.readTree(data)
          if (!json.isObject) failed = true
          else if (anthropic) onAnthropic(event, json)
          else onOpenAi(json)
        } catch { case NonFatal(_) => failed = true }
    }

  private def onOpenAi(json: JsonNode): Unit =
    if (json.hasNonNull("error")) failed = true
    else {
      val usage = json.path("usage")
      inputTokens = count(usage, "prompt_tokens").orElse(inputTokens)
      outputTokens = count(usage, "completion_tokens").orElse(outputTokens)
      var token = false
      json.path("choices").forEach { choice =>
        val delta = choice.path("delta")
        val text = delta.path("content")
        if (keepContent && text.isTextual) content.append(text.asText())
        if (nonEmpty(delta, "content") || nonEmpty(delta, "reasoning_content") || nonEmpty(delta, "reasoning"))
          token = true
        delta.path("tool_calls").forEach { call =>
          if (nonEmpty(call.path("function"), "arguments")) token = true
        }
      }
      if (token) onToken()
    }

  private def onAnthropic(event: String, json: JsonNode): Unit =
    (if (event.isEmpty) json.path("type").asText() else event) match {
      case "error"         => failed = true
      case "message_stop"  => ended = true
      case "message_start" =>
        inputTokens = count(json.path("message").path("usage"), "input_tokens").orElse(inputTokens)
      case "message_delta" => outputTokens = count(json.path("usage"), "output_tokens").orElse(outputTokens)
      case "content_block_delta" =>
        val delta = json.path("delta")
        delta.path("type").asText() match {
          case "text_delta" if nonEmpty(delta, "text") =>
            if (keepContent) content.append(delta.path("text").asText())
            onToken()
          case "thinking_delta" if nonEmpty(delta, "thinking")       => onToken()
          case "input_json_delta" if nonEmpty(delta, "partial_json") => onToken()
          case _                                                     =>
        }
      case _ =>
    }

  private def nonEmpty(node: JsonNode, field: String): Boolean = {
    val value = node.path(field)
    value.isTextual && !value.asText().isEmpty
  }

  private def count(node: JsonNode, field: String): Option[Long] = {
    val value = node.path(field)
    val number = value.asDouble()
    // 7.0 is 7; negative and fractional counts are ignored
    if (value.isNumber && number >= 0 && number <= Long.MaxValue && number == math.rint(number)) Some(value.asLong())
    else None
  }

  private def onToken(): Unit = {
    if (tokenEvents == 0) firstToken = now
    lastToken = now
    tokenEvents += 1
  }

  /** `endNanos` is when the end marker, the error or the close was seen. */
  def result(startNanos: Long, endNanos: Long, status: Int): LlmResult = {
    val duration = endNanos - startNanos
    val durationMs = NANOSECONDS.toMillis(duration)
    if (failed || !ended)
      LlmResult(status, Some(if (failed) "provider_error" else "stream_truncated"), durationMs, content = content.toString)
    else
      LlmResult(
        status,
        None,
        durationMs,
        ttftMs = if (tokenEvents > 0) Some(NANOSECONDS.toMillis(firstToken - startNanos)) else None,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        interTokenLatencyMs = outputTokens
          .filter(n => n >= 2 && tokenEvents >= 2)
          .map(n => (lastToken - firstToken) / 1e6 / (n - 1)),
        outputTokensPerSecond = outputTokens.filter(_ => duration > 0).map(n => n / (duration / 1e9)),
        content = content.toString
      )
  }
}
