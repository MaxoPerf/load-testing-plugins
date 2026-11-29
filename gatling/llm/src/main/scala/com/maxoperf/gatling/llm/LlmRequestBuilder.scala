package com.maxoperf.gatling.llm

import com.fasterxml.jackson.databind.node.ObjectNode
import io.gatling.core.action.Action
import io.gatling.core.action.builder.ActionBuilder
import io.gatling.core.session.Expression
import io.gatling.core.session.el._
import io.gatling.core.structure.ScenarioContext
import scala.concurrent.duration._
import scala.util.control.NonFatal

object LlmBody {

  /** `extraBody` first, then the fields that always win. Throws on an `extraBody` that is not an object. */
  def json(
      provider: String,
      model: String,
      messages: Seq[(String, String)],
      extraBody: Option[String],
      includeUsage: Boolean
  ): Array[Byte] = {
    val mapper = LlmStream.mapper
    val root = extraBody match {
      case Some(text) =>
        mapper.readTree(text) match {
          case node: ObjectNode => node
          case _                => throw new IllegalArgumentException("extraBody must be a JSON object")
        }
      case None => mapper.createObjectNode()
    }
    root.put("model", model)
    val array = root.putArray("messages")
    messages.foreach { case (role, content) => array.addObject().put("role", role).put("content", content) }
    root.put("stream", true)
    if (provider == "anthropic") {
      if (!root.has("max_tokens")) root.put("max_tokens", 1024)
    } else if (includeUsage) {
      val options = root.get("stream_options") match {
        case node: ObjectNode => node
        case _                => root.putObject("stream_options")
      }
      options.put("include_usage", true)
    }
    mapper.writeValueAsBytes(root)
  }
}

final case class LlmConfig(
    name: String,
    provider: Option[String] = None,
    baseUrl: Option[String] = None,
    apiKey: Option[String] = None,
    model: Option[String] = None,
    messages: Vector[(String, String)] = Vector.empty,
    extraBody: Option[String] = None,
    includeUsage: Boolean = true,
    requestTimeout: FiniteDuration = 120.seconds,
    ttftRow: Option[Boolean] = None
) {
  // The key must not reach a log through a printed builder.
  override def toString: String =
    copy(apiKey = apiKey.map(_ => "<redacted>")).productIterator.mkString("LlmConfig(", ",", ")")

  // An explicit .ttftRow(...) beats the environment.
  def ttftRowEnabled: Boolean = ttftRow.getOrElse(sys.env.get("MAXOPERF_LLM_TTFT_ROW").contains("1"))
}

/** Immutable; every method returns a new builder. All strings are Gatling Expression Language. */
final case class LlmRequestBuilder(config: LlmConfig) extends ActionBuilder {

  def openai: LlmRequestBuilder = copy(config.copy(provider = Some("openai")))
  def anthropic: LlmRequestBuilder = copy(config.copy(provider = Some("anthropic")))

  /** openai: including `/v1`. anthropic: without it. */
  def baseUrl(url: String): LlmRequestBuilder = copy(config.copy(baseUrl = Some(url)))
  def apiKey(key: String): LlmRequestBuilder = copy(config.copy(apiKey = Some(key)))
  def model(model: String): LlmRequestBuilder = copy(config.copy(model = Some(model)))
  def message(role: String, content: String): LlmRequestBuilder =
    copy(config.copy(messages = config.messages :+ ((role, content))))

  /** A JSON object of further body fields. `model`, `messages` and `stream` cannot be replaced. */
  def extraBody(json: String): LlmRequestBuilder = copy(config.copy(extraBody = Some(json)))

  /** openai only: ask for usage with `stream_options`. Turn off for servers that reject it. */
  def includeUsage(include: Boolean): LlmRequestBuilder = copy(config.copy(includeUsage = include))

  /** Limit for the whole call, 120 s by default. */
  def requestTimeout(timeout: FiniteDuration): LlmRequestBuilder = copy(config.copy(requestTimeout = timeout))

  /** Also log `<name> [ttft]` for successful calls that have a first token. */
  def ttftRow: LlmRequestBuilder = ttftRow(true)
  def ttftRow(enabled: Boolean): LlmRequestBuilder = copy(config.copy(ttftRow = Some(enabled)))

  override def build(ctx: ScenarioContext, next: Action): Action = {
    def required(value: Option[String], what: String): String =
      value.getOrElse(throw new IllegalArgumentException(s"llm(${config.name}): $what is required"))
    require(config.requestTimeout > Duration.Zero, s"llm(${config.name}): requestTimeout must be positive")
    val provider = required(config.provider, "openai or anthropic")
    val baseUrl = required(config.baseUrl, "baseUrl").el[String]
    val model = required(config.model, "model").el[String]
    // An Expression Language parse error quotes its input, so the key's is replaced.
    val apiKey: Option[Expression[String]] = config.apiKey.map { key =>
      try key.el[String]
      catch {
        case NonFatal(_) => throw new IllegalArgumentException(s"llm(${config.name}): invalid apiKey expression")
      }
    }
    new LlmAction(
      config.name.el[String],
      provider,
      baseUrl,
      apiKey,
      model,
      config.messages.map { case (role, content) => (role.el[String], content.el[String]) },
      config.extraBody.map(_.el[String]),
      config.includeUsage,
      java.time.Duration.ofNanos(config.requestTimeout.toNanos),
      config.ttftRowEnabled,
      ctx.coreComponents.statsEngine,
      ctx.coreComponents.clock,
      next
    )
  }
}
