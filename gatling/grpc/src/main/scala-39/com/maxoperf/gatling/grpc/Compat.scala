package com.maxoperf.gatling.grpc

import io.gatling.commons.validation.Failure
import io.gatling.core.check.Check
import io.gatling.core.session.Session
import io.gatling.jdk.util.StringBuilderPool

/** The few Gatling internals that differ between the supported versions. This is Gatling 3.9.5. */
private[gatling] object Compat {

  def applyChecks[R](response: R, session: Session, checks: List[Check[R]]): (Session, Option[Failure]) =
    Check.check(response, session, checks, preparedCache = null)

  def stringBuilder(): java.lang.StringBuilder = StringBuilderPool.DEFAULT.get()
}
