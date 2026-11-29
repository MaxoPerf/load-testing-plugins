package com.maxoperf.gatling.llm

/** Scala DSL: `import com.maxoperf.gatling.llm.Predef._`. */
object Predef {

  /** One streaming LLM request, logged under `name`. */
  def llm(name: String): LlmRequestBuilder = LlmRequestBuilder(LlmConfig(name))
}
