package com.maxoperf.gatling.llm.javaapi

import com.maxoperf.gatling.llm.Predef

/** Java DSL: `import static com.maxoperf.gatling.llm.javaapi.LlmDsl.*;` */
object LlmDsl {

  /** One streaming LLM request, logged under `name`. */
  def llm(name: String): LlmJavaBuilder = new LlmJavaBuilder(Predef.llm(name))
}
