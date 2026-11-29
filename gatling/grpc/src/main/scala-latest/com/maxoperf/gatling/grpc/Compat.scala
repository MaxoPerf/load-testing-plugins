package com.maxoperf.gatling.grpc

import io.gatling.commons.validation.Failure
import io.gatling.core.check.Check
import io.gatling.core.session.Session
import io.gatling.shared.util.StringBuilderPool

/** The few Gatling internals that differ between the supported versions. This is the latest Gatling. */
private[gatling] object Compat {

  def applyChecks[R](response: R, session: Session, checks: List[Check[R]]): (Session, Option[Failure]) =
    Check.applyChecks(response, session, checks)

  def stringBuilder(): java.lang.StringBuilder = StringBuilderPool.DEFAULT.get()
}
