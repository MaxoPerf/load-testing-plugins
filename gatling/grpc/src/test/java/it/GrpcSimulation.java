package it;

import static com.maxoperf.gatling.grpc.javaapi.GrpcDsl.*;
import static io.gatling.javaapi.core.CoreDsl.*;

import com.maxoperf.gatling.grpc.javaapi.GrpcProtocolBuilder;
import com.maxoperf.testkit.EchoGrpc;
import com.maxoperf.testkit.EchoReply;
import com.maxoperf.testkit.EchoRequest;
import io.gatling.javaapi.core.Assertion;
import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.PopulationBuilder;
import io.gatling.javaapi.core.Session;
import io.gatling.javaapi.core.Simulation;
import io.grpc.Grpc;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.TlsChannelCredentials;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Every Java DSL case, selected with -Dit.case. Each sample is asserted per request name, session
 * values are appended to the file -Dit.out.
 */
public class GrpcSimulation extends Simulation {

  private static final String UNARY = "/testkit.Echo/Unary";
  private static final String SERVER = "/testkit.Echo/ServerStream";
  private static final String CLIENT = "/testkit.Echo/ClientStream";
  private static final String BIDI = "/testkit.Echo/BidiStream";

  private static final int PORT = Integer.getInteger("it.grpc.port");

  private final AtomicInteger serverMessages = new AtomicInteger();
  private final AtomicInteger bidiMessages = new AtomicInteger();

  public GrpcSimulation() {
    Map<String, Runnable> cases =
        Map.of("four", this::four, "tls", this::tls, "meta", this::meta, "early", this::early,
            "interrupted", this::interrupted, "debug", this::debug);
    cases.get(System.getProperty("it.case")).run();
  }

  private static GrpcProtocolBuilder plaintext() {
    return grpc(ManagedChannelBuilder.forTarget("localhost:" + PORT).usePlaintext());
  }

  private static EchoRequest request(String message) {
    return EchoRequest.newBuilder().setMessage(message).build();
  }

  private static Function<Session, EchoRequest> fixed(EchoRequest request) {
    return session -> request;
  }

  private void four() {
    var server = serverStream(EchoGrpc.getServerStreamMethod(), "s");
    var bidi = bidiStream(EchoGrpc.getBidiStreamMethod(), "b");
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");

    ChainBuilder chain =
        exec(rpc(EchoGrpc.getUnaryMethod())
                .payload(session -> request("hi " + session.userId()))
                .saveAs("unary", EchoReply::getMessage))
            .exec(server
                .start(fixed(EchoRequest.newBuilder().setMessage("s").setCount(3).build()))
                .checkMessage(
                    reply -> serverMessages.incrementAndGet() > 0 && reply.getMessage().equals("s"),
                    "wrong server message"))
            .exec(server.awaitEnd())
            .exec(client.connect().saveAs("client", EchoReply::getMessage))
            .exec(client.send(fixed(request("a"))))
            .exec(client.send(fixed(request("b"))))
            .exec(client.send(fixed(request("c"))))
            .exec(client.completeAndWait())
            .exec(bidi.connect()
                .checkMessage(reply -> bidiMessages.incrementAndGet() > 0, "unused"))
            .exec(bidi.send(fixed(request("x"))))
            .exec(bidi.send(fixed(request("y"))))
            .exec(bidi.completeAndAwaitEnd())
            .exec(session -> {
              record("unary", session.getString("unary"));
              record("client", session.getString("client"));
              record("serverMessages", serverMessages.get());
              record("bidiMessages", bidiMessages.get());
              record("failed", session.isFailed());
              record("streamsLeft", session.contains("s") || session.contains("b") || session.contains("c"));
              return session;
            });

    setUp(scenario("four").exec(chain).injectOpen(atOnceUsers(1)))
        .protocols(plaintext())
        .assertions(
            once(UNARY), once(SERVER), once(CLIENT), once(BIDI),
            global().allRequests().count().is(4L),
            global().failedRequests().count().is(0L));
  }

  private void tls() {
    File certs = new File(System.getProperty("it.certs"));
    File ca = new File(certs, "ca.pem");
    try {
      var trusted = TlsChannelCredentials.newBuilder().trustManager(ca).build();
      var identified =
          TlsChannelCredentials.newBuilder()
              .trustManager(ca)
              .keyManager(new File(certs, "client.pem"), new File(certs, "client.key"))
              .build();
      setUp(
              secured("tls", Integer.getInteger("it.grpc.tls.port"), trusted),
              secured("mtls", Integer.getInteger("it.grpc.mtls.port"), identified),
              secured("anonymous", Integer.getInteger("it.grpc.mtls.port"), trusted))
          .assertions(
              details("tls", UNARY).successfulRequests().count().is(1L),
              details("mtls", UNARY).successfulRequests().count().is(1L),
              details("anonymous", UNARY).failedRequests().count().is(1L),
              global().allRequests().count().is(3L));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static PopulationBuilder secured(
      String name, int port, io.grpc.ChannelCredentials credentials) {
    return scenario(name)
        .exec(group(name).on(
            exec(rpc(EchoGrpc.getUnaryMethod()).payload(fixed(request(name))))))
        .injectOpen(atOnceUsers(1))
        .protocols(grpc(Grpc.newChannelBuilder("localhost:" + port, credentials)));
  }

  private void meta() {
    EchoRequest slow = EchoRequest.newBuilder().setDelayMs(2000).build();
    EchoRequest notFound = EchoRequest.newBuilder().setFailCode(5).build();
    var server = serverStream(EchoGrpc.getServerStreamMethod(), "s");
    var bidi = bidiStream(EchoGrpc.getBidiStreamMethod(), "b");
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");
    var picky = bidiStream(EchoGrpc.getBidiStreamMethod(), "p");

    ChainBuilder chain =
        exec(session -> session.set("token", "abc"))
            .exec(group("auth").on(
                exec(rpc(EchoGrpc.getUnaryMethod())
                    .payload(fixed(request("hi")))
                    .header("authorization", "Bearer #{token}")
                    .saveAs("auth", EchoReply::getAuth))))
            .exec(group("deadline").on(
                exec(rpc(EchoGrpc.getUnaryMethod())
                    .payload(fixed(slow))
                    .deadline(Duration.ofMillis(500)))))
            .exec(group("streamDeadline").on(
                exec(server
                        .start(fixed(EchoRequest.newBuilder().setCount(1).setDelayMs(2000).build()))
                        .deadline(Duration.ofMillis(500)))
                    .exec(server.awaitEnd())))
            .exec(group("notFound").on(
                exec(rpc(EchoGrpc.getUnaryMethod()).payload(fixed(notFound)))))
            .exec(group("expected").on(
                exec(rpc(EchoGrpc.getUnaryMethod())
                        .payload(fixed(notFound))
                        .expectStatus(Status.Code.NOT_FOUND))
                    .exec(server.start(fixed(notFound)).expectStatus(Status.Code.NOT_FOUND))
                    .exec(server.awaitEnd())))
            .exec(session -> session.markAsSucceeded())
            .exec(group("stream").on(
                exec(server.start(fixed(notFound))).exec(server.awaitEnd())))
            .exec(session -> {
              record("auth", session.getString("auth"));
              record("failedAfterStream", session.isFailed());
              record("streamLeft", session.contains("s"));
              return session.markAsSucceeded();
            })
            .exec(group("stream").on(
                exec(bidi.connect())
                    .exec(bidi.send(fixed(notFound)))
                    .exec(bidi.completeAndAwaitEnd())
                    .exec(client.connect())
                    .exec(client.send(fixed(notFound)))
                    .exec(client.completeAndWait())))
            .exec(group("rejected").on(
                exec(picky.connect().checkMessage(reply -> false, "message rejected"))
                    .exec(picky.send(fixed(request("x"))))
                    .exec(picky.completeAndAwaitEnd())))
            .exec(session -> {
              record("failedAfterRejected", session.isFailed());
              return session;
            });

    setUp(scenario("meta").exec(chain).injectOpen(atOnceUsers(1)))
        .protocols(plaintext().shareChannel().header("x-trace", "t1"))
        .assertions(
            details("auth", UNARY).successfulRequests().count().is(1L),
            details("deadline", UNARY).failedRequests().count().is(1L),
            details("deadline", UNARY).responseTime().max().lt(1900),
            details("streamDeadline", SERVER).failedRequests().count().is(1L),
            details("notFound", UNARY).failedRequests().count().is(1L),
            details("expected", UNARY).successfulRequests().count().is(1L),
            details("expected", SERVER).successfulRequests().count().is(1L),
            details("stream", SERVER).failedRequests().count().is(1L),
            details("stream", BIDI).failedRequests().count().is(1L),
            details("stream", CLIENT).failedRequests().count().is(1L),
            details("rejected", BIDI).failedRequests().count().is(1L),
            global().allRequests().count().is(10L));
  }

  /** The server ends the client stream before the client completes it. */
  private void early() {
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");
    ChainBuilder chain =
        exec(client.connect())
            .exec(client.send(fixed(EchoRequest.newBuilder().setFailCode(5).build())))
            .pause(Duration.ofSeconds(1))
            .exec(client.send(fixed(request("late"))))
            .exec(client.completeAndWait());
    setUp(scenario("early").exec(chain).injectOpen(atOnceUsers(1)))
        .protocols(plaintext())
        .assertions(
            details(CLIENT).failedRequests().count().is(1L),
            details(CLIENT).responseTime().min().gte(0),
            details(CLIENT).responseTime().max().lt(900),
            global().allRequests().count().is(1L));
  }

  /** Calls of every type still open when maxDuration stops the test. */
  private void interrupted() {
    EchoRequest slow = EchoRequest.newBuilder().setCount(1).setDelayMs(10_000).build();
    var server = serverStream(EchoGrpc.getServerStreamMethod(), "s");
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");
    setUp(
            scenario("quick")
                .exec(rpc(EchoGrpc.getUnaryMethod()).payload(fixed(request("quick"))))
                .injectOpen(atOnceUsers(1)),
            scenario("unary")
                .exec(group("cut").on(
                    exec(rpc(EchoGrpc.getUnaryMethod()).payload(fixed(slow)))))
                .injectOpen(atOnceUsers(1)),
            scenario("server")
                .exec(server.start(fixed(slow)))
                .exec(server.awaitEnd())
                .injectOpen(atOnceUsers(1)),
            scenario("client")
                .exec(client.connect())
                .exec(client.send(fixed(slow)))
                .exec(client.completeAndWait())
                .injectOpen(atOnceUsers(1)))
        .protocols(plaintext())
        .maxDuration(Duration.ofSeconds(2))
        .assertions(global().allRequests().count().is(1L), global().failedRequests().count().is(0L));
  }

  /** Failing calls of every type with a credential in their metadata. */
  private void debug() {
    EchoRequest notFound = EchoRequest.newBuilder().setFailCode(5).build();
    var server = serverStream(EchoGrpc.getServerStreamMethod(), "s");
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");
    var bidi = bidiStream(EchoGrpc.getBidiStreamMethod(), "b");
    String auth = "Bearer #{token}";
    ChainBuilder chain =
        exec(session -> session.set("token", System.getProperty("it.token")))
            .exec(rpc(EchoGrpc.getUnaryMethod()).payload(fixed(notFound)).header("authorization", auth))
            .exec(server.start(fixed(notFound)).header("authorization", auth))
            .exec(server.awaitEnd())
            .exec(client.connect().header("authorization", auth))
            .exec(client.send(fixed(notFound)))
            .exec(client.completeAndWait())
            .exec(bidi.connect().header("authorization", auth))
            .exec(bidi.send(fixed(notFound)))
            .exec(bidi.completeAndAwaitEnd());
    setUp(scenario("debug").exec(chain).injectOpen(atOnceUsers(1)))
        .protocols(plaintext())
        .assertions(global().failedRequests().count().is(4L));
  }

  private static Assertion once(String name) {
    return details(name).successfulRequests().count().is(1L);
  }

  private static synchronized void record(String key, Object value) {
    try {
      Files.write(
          Path.of(System.getProperty("it.out")),
          List.of(key + "=" + value),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
