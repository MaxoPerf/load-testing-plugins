// Derived from phiSgr/gatling-ext (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.ext

import io.gatling.commons.validation.{Validation, safely}
import io.gatling.core.check.CheckBuilder.Find
import io.gatling.core.check._
import io.gatling.core.session.ExpressionSuccessWrapper

private[gatling] object ResponseExtract {

  class SingleExtractor[T, X](f: T => Validation[Option[X]], override val name: String) extends Extractor[T, X] {
    override def apply(prepared: T): Validation[Option[X]] = safely()(f(prepared))
    override val arity = "find"
  }

  def extract[T, X](
    f: T => Validation[Option[X]],
    name: String = "response"
  ): Find[ResponseExtract, T, X] =
    // positional arguments: the second parameter's name differs between Gatling versions
    new Find.Default(new SingleExtractor[T, X](f, name).expressionSuccess, true)
}

// phantom type for implicit materializer resolution
trait ResponseExtract
