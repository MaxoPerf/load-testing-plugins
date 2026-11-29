// Derived from phiSgr/gatling-grpc (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.action

import com.maxoperf.gatling.grpc.util.getFromSession
import io.gatling.commons.util.Clock
import io.gatling.commons.validation.Validation
import io.gatling.core.action.{Action, ExitableAction, RequestAction}
import io.gatling.core.session.{Expression, Session}
import io.gatling.core.stats.StatsEngine
import io.gatling.core.structure.ScenarioContext
import io.gatling.core.util.NameGen

abstract class StreamMessageAction(
  override val requestName: Expression[String],
  streamName: Expression[String],
  ctx: ScenarioContext,
  override val next: Action,
  baseName: String,
  val direction: String
) extends RequestAction
  with ExitableAction
  with NameGen {
  final def fetchCall[Call](callClass: Class[Call], session: Session): Validation[Call] =
    streamName(session).flatMap { name =>
      getFromSession[Call](callClass, session, name)
        .mapFailure(m => s"Couldn't fetch open $direction stream: $m")
    }

  override def statsEngine: StatsEngine = ctx.coreComponents.statsEngine
  override def clock: Clock = ctx.coreComponents.clock

  override val name: String = genName(direction + baseName)
}
