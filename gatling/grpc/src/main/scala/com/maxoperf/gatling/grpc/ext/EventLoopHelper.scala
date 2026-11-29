// Derived from phiSgr/gatling-ext (Apache-2.0), modified by MaxoPerf.
package com.maxoperf.gatling.grpc.ext

import io.netty.channel.EventLoop

object EventLoopHelper {
  implicit class RichEventLoop(private val eventLoop: EventLoop) extends AnyVal {
    /**
     * Runs `command` on the virtual user's event loop. Once the test is stopping nothing runs, so a
     * call interrupted by the stop records no sample.
     */
    def checkAndExecute(command: Runnable): Unit = {
      if (!eventLoop.isShuttingDown) eventLoop.execute(command)
    }
  }
}
