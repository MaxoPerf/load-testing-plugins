package com.maxoperf.gatling.llm

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.{CompletableFuture, CompletionException, CompletionStage, Flow, ScheduledExecutorService}
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

object LlmTransport {

  // HTTP/1.1: a shared client would put all HTTP/2 calls on one connection and hit its stream limit.
  // Redirects are not followed (the JDK default).
  private lazy val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

  /** Left is a fixed message: the JDK's own exceptions quote header values (the API key) and URLs. */
  def request(
      provider: String,
      baseUrl: String,
      apiKey: Option[String],
      body: Array[Byte],
      timeout: Duration
  ): Either[String, HttpRequest] = {
    val anthropic = provider == "anthropic"
    val path = if (anthropic) "/v1/messages" else "/chat/completions"
    val builder =
      try
        HttpRequest
          .newBuilder(URI.create(baseUrl.stripSuffix("/") + path))
          .timeout(timeout)
          .header("Content-Type", "application/json")
          .header("Accept", "text/event-stream")
          .POST(HttpRequest.BodyPublishers.ofByteArray(body))
      catch { case _: IllegalArgumentException => return Left("config_error: invalid_url") }
    val trimmed = apiKey.map(_.trim).filter(_.nonEmpty)
    try {
      if (anthropic) {
        builder.header("anthropic-version", "2023-06-01")
        trimmed.foreach(builder.header("x-api-key", _))
      } else trimmed.foreach(key => builder.header("Authorization", "Bearer " + key))
      Right(builder.build())
    } catch { case _: IllegalArgumentException => Left("config_error: invalid_request_header") }
  }

  /**
   * Sends and calls `done` exactly once, on a JDK or scheduler thread. The request's timeout is the
   * limit for the whole call; `scheduler` enforces it while the body streams.
   */
  def send(
      request: HttpRequest,
      provider: String,
      scheduler: ScheduledExecutorService,
      done: Consumer[LlmResult]
  ): Unit = new Call(provider, done).start(request, scheduler)

  private final class Call(provider: String, done: Consumer[LlmResult]) extends HttpResponse.BodySubscriber[Void] {
    private val reported = new AtomicBoolean
    private val body = new CompletableFuture[Void]
    private val stream = new LlmStream(provider, keepContent = false)
    private var startNanos = 0L
    @volatile private var status = 0
    @volatile private var expired = false
    @volatile private var subscription: Flow.Subscription = _

    def start(request: HttpRequest, scheduler: ScheduledExecutorService): Unit = {
      startNanos = System.nanoTime()
      val response = client.sendAsync[Void](
        request,
        (info: HttpResponse.ResponseInfo) => {
          status = info.statusCode()
          if (status / 100 != 2) fail("http_" + status)
          this
        }
      )
      // HttpRequest.timeout stops waiting at the response headers; this one covers the body too.
      val expire: Runnable = () => {
        fail("timeout")
        expired = true
        val current = subscription
        if (current != null) current.cancel()
        response.cancel(true)
      }
      val deadline = scheduler.schedule(expire, request.timeout().get().toNanos, NANOSECONDS)
      response.whenComplete { (_, error) =>
        deadline.cancel(false)
        if (error != null) fail(code(error))
      }
    }

    private def code(error: Throwable): String = error match {
      case e: CompletionException if e.getCause != null => code(e.getCause)
      case _: HttpTimeoutException                      => "timeout" // connect timeouts included
      case _ if status / 100 == 2                       => "stream_truncated"
      case _                                            => "connect_error"
    }

    private def report(result: => LlmResult): Unit =
      if (reported.compareAndSet(false, true)) done.accept(result)

    private def fail(errorCode: String): Unit =
      report(LlmResult(status, Some(errorCode), NANOSECONDS.toMillis(System.nanoTime() - startNanos)))

    override def onSubscribe(s: Flow.Subscription): Unit = {
      subscription = s
      if (expired) s.cancel() else s.request(Long.MaxValue)
    }

    // Reported at the end marker; the rest is still drained so the connection is reused.
    override def onNext(buffers: java.util.List[ByteBuffer]): Unit =
      if (!reported.get) {
        val now = System.nanoTime()
        buffers.forEach(buffer => stream.feed(buffer, now))
        if (stream.done) report(stream.result(startNanos, now, status))
      }

    override def onError(error: Throwable): Unit = body.completeExceptionally(error)

    override def onComplete(): Unit = {
      report(stream.result(startNanos, System.nanoTime(), status))
      body.complete(null)
    }

    override def getBody: CompletionStage[Void] = body
  }
}
