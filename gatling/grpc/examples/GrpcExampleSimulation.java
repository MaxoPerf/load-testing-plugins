import static com.maxoperf.gatling.grpc.javaapi.GrpcDsl.*;
import static io.gatling.javaapi.core.CoreDsl.*;

import com.maxoperf.testkit.EchoGrpc;
import com.maxoperf.testkit.EchoReply;
import com.maxoperf.testkit.EchoRequest;
import io.gatling.javaapi.core.Simulation;
import io.grpc.ManagedChannelBuilder;
import java.time.Duration;

/** All four call types against the echo service in echo.proto. Run with examples/run.sh. */
public class GrpcExampleSimulation extends Simulation {

  private static final String TARGET = System.getProperty("target", "localhost:50051");

  private static EchoRequest request(String message) {
    return EchoRequest.newBuilder().setMessage(message).setCount(3).build();
  }

  {
    var server = serverStream(EchoGrpc.getServerStreamMethod(), "server");
    var client = clientStream(EchoGrpc.getClientStreamMethod(), "client");
    var bidi = bidiStream(EchoGrpc.getBidiStreamMethod(), "bidi");

    var calls =
        exec(rpc(EchoGrpc.getUnaryMethod())
                .payload(session -> request("hi " + session.userId()))
                .header("x-user", "#{userId}")
                .deadline(Duration.ofSeconds(5))
                .saveAs("reply", EchoReply::getMessage))
            .exec(server
                .start(session -> request("stream"))
                .checkMessage(reply -> reply.getMessage().equals("stream"), "unexpected message"))
            .exec(server.awaitEnd())
            .exec(client.connect())
            .exec(client.send(session -> request("a")))
            .exec(client.send(session -> request("b")))
            .exec(client.completeAndWait())
            .exec(bidi.connect())
            .exec(bidi.send(session -> request("x")))
            .exec(bidi.completeAndAwaitEnd());

    setUp(
            scenario("grpc")
                .exec(session -> session.set("userId", session.userId()))
                .exec(calls)
                .injectOpen(rampUsers(10).during(Duration.ofSeconds(5))))
        .protocols(grpc(ManagedChannelBuilder.forTarget(TARGET).usePlaintext()))
        .assertions(global().failedRequests().count().is(0L));
  }
}
