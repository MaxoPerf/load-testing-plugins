package com.maxoperf.gatling.llm.javaapi

import com.maxoperf.gatling.llm.LlmRequestBuilder
import java.time.Duration
import scala.concurrent.duration._

/** Java view of [[com.maxoperf.gatling.llm.LlmRequestBuilder]]; see there for each option. */
final class LlmJavaBuilder(wrapped: LlmRequestBuilder) extends io.gatling.javaapi.core.ActionBuilder {

  private def next(builder: LlmRequestBuilder): LlmJavaBuilder = new LlmJavaBuilder(builder)

  def openai(): LlmJavaBuilder = next(wrapped.openai)
  def anthropic(): LlmJavaBuilder = next(wrapped.anthropic)
  def baseUrl(url: String): LlmJavaBuilder = next(wrapped.baseUrl(url))
  def apiKey(key: String): LlmJavaBuilder = next(wrapped.apiKey(key))
  def model(model: String): LlmJavaBuilder = next(wrapped.model(model))
  def message(role: String, content: String): LlmJavaBuilder = next(wrapped.message(role, content))
  def extraBody(json: String): LlmJavaBuilder = next(wrapped.extraBody(json))
  def includeUsage(include: Boolean): LlmJavaBuilder = next(wrapped.includeUsage(include))
  def requestTimeout(timeout: Duration): LlmJavaBuilder = next(wrapped.requestTimeout(timeout.toNanos.nanos))
  def ttftRow(): LlmJavaBuilder = next(wrapped.ttftRow(true))
  def ttftRow(enabled: Boolean): LlmJavaBuilder = next(wrapped.ttftRow(enabled))

  override def asScala(): io.gatling.core.action.builder.ActionBuilder = wrapped
}
