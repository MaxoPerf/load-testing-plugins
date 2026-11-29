# MaxoPerf gRPC for Gatling

Load test gRPC services from Gatling: unary, server streaming, client streaming and bidirectional
calls, from Java or Scala simulations. Plaintext, TLS and mTLS, per-call metadata, deadlines and
checks.

A fork of the archived Apache-2.0 [phiSgr/gatling-grpc](https://github.com/phiSgr/gatling-grpc),
cut down and ported to newer Gatling. It is independent of Gatling's own gRPC module and contains no
code from it. Works without MaxoPerf; it sends nothing anywhere.

## Install

Take the self-contained `-all` jar of your Gatling line from the GitHub release and check it against
`SHA256SUMS`:

| Gatling | Jar |
| --- | --- |
| 3.16.x | `maxoperf-gatling-grpc-0.1.0-all.jar` |
| 3.9.5 | `maxoperf-gatling-grpc-gatling39-0.1.0-all.jar` |

```bash
base=https://github.com/MaxoPerf/load-testing-plugins/releases/download/gatling-grpc-v0.1.0
curl -fLO "$base/maxoperf-gatling-grpc-0.1.0-all.jar"
curl -fLO "$base/SHA256SUMS"
sha256sum -c --ignore-missing SHA256SUMS
```

Put it on the simulation's compile and run classpath: the `lib/` directory of a Gatling bundle, or
your build tool's local-file test dependency. It brings grpc-java 1.76.0 (with its shaded netty),
protobuf-java 4.36.2 and guava. The jars without `-all` hold the plugin only, for builds that manage
those dependencies themselves.

## Compile your stubs

The plugin uses your generated grpc-java classes; there is no server reflection. Generate them with
protoc 4.36.2 or older (newer generated code needs a newer protobuf runtime than the jar has):

```bash
central=https://repo1.maven.org/maven2
curl -fL -o protoc "$central/com/google/protobuf/protoc/4.36.2/protoc-4.36.2-linux-x86_64.exe"
curl -fL -o protoc-gen-grpc-java \
  "$central/io/grpc/protoc-gen-grpc-java/1.76.0/protoc-gen-grpc-java-1.76.0-linux-x86_64.exe"
chmod +x protoc protoc-gen-grpc-java

mkdir -p src classes
./protoc --plugin=protoc-gen-grpc-java=./protoc-gen-grpc-java \
  --java_out=src --grpc-java_out=src --grpc-java_opt=@generated=omit -I. echo.proto
javac --release 11 -d classes -cp maxoperf-gatling-grpc-0.1.0-all.jar $(find src -name '*.java')
jar cf stubs.jar -C classes .
```

## Example

Java:

```java
import static com.maxoperf.gatling.grpc.javaapi.GrpcDsl.*;

var protocol = grpc(ManagedChannelBuilder.forTarget("localhost:50051").usePlaintext());

exec(rpc(EchoGrpc.getUnaryMethod())             // sample "/testkit.Echo/Unary"
    .payload(session -> EchoRequest.newBuilder().setMessage("hi").build())
    .header("authorization", "Bearer #{token}")
    .deadline(Duration.ofSeconds(5))
    .expectStatus(Status.Code.OK)
    .saveAs("reply", EchoReply::getMessage));

var server = serverStream(EchoGrpc.getServerStreamMethod(), "s");
exec(server.start(session -> request).checkMessage(reply -> reply.getIndex() >= 0, "bad index"))
    .exec(server.awaitEnd());

var bidi = bidiStream(EchoGrpc.getBidiStreamMethod(), "b");
exec(bidi.connect()).exec(bidi.send(session -> request)).exec(bidi.completeAndAwaitEnd());

var client = clientStream(EchoGrpc.getClientStreamMethod(), "c");
exec(client.connect()).exec(client.send(session -> request)).exec(client.completeAndWait());
```

Scala:

```scala
import com.maxoperf.gatling.grpc.Predef._

val authorization = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
val protocol = grpc(managedChannelBuilder("localhost:50051").usePlaintext())

exec(rpc(EchoGrpc.getUnaryMethod)
  .payload(EchoRequest.newBuilder.setMessage("hi").build())
  .header(authorization)("Bearer #{token}")
  .deadline(5.seconds)
  .check(statusCode is Status.Code.OK)
  .extract(_.getMessage.some)(_ saveAs "reply"))

// your own sample name
exec(grpc("greeting").rpc(EchoGrpc.getUnaryMethod).payload(request))

val server = serverStream(EchoGrpc.getServerStreamMethod, "s")
exec(server.start(request)).exec(server.reconciliate(waitFor = StreamEnd))

val bidi = bidiStream(EchoGrpc.getBidiStreamMethod, "b")
exec(bidi.connect).exec(bidi.send(request)).exec(bidi.complete(waitFor = StreamEnd))

val client = clientStream(EchoGrpc.getClientStreamMethod, "c")
exec(client.connect).exec(client.send(request)).exec(client.completeAndWait)
```

TLS and mTLS use grpc-java's own channel credentials, in either language:

```java
grpc(io.grpc.Grpc.newChannelBuilder("localhost:50053", TlsChannelCredentials.newBuilder()
    .trustManager(new File("ca.pem"))
    .keyManager(new File("client.pem"), new File("client.key"))   // mTLS only
    .build()))
```

Complete simulations are in [`examples/`](examples); `TARGET=host:port examples/run.sh` runs the
Java one in Docker against a server that implements [`echo.proto`](../../specs/echo.proto).

## What is recorded

- One sample per call. A stream is one sample, from the start of the call to its end, however many
  messages it carries.
- The name is the full method, `/package.Service/Method`, unless you give your own (Scala).
- A sample is OK only for status `OK` (or the status you expect) with every check passing. A
  conditional status check whose condition is false does not count: `OK` is then required. The
  response code is the status name, and a failure message starts with it
  (`UNAVAILABLE: ...`). A failed message check of a stream fails the stream's sample.
- Nothing is recorded for a call you cancel on purpose (`cancelStream`, any stream type), or for a call still open when the test stops
  (`maxDuration`). Rejoin every stream: a virtual user that ends with a stream open loses its sample
  (without `shareChannel`), and a client stream is recorded only by `completeAndWait`.

A stream runs beside the virtual user. Its failure marks the user as failed when you rejoin it
(`reconciliate`, `complete`, `awaitEnd`), and values saved by message checks of a server or bidi
stream stay inside the stream.

## Options

| Where | Option | Meaning | Default |
| --- | --- | --- | --- |
| protocol | `shareChannel` | one channel for all virtual users | one per user |
| protocol | `disableWarmUp` | skip the first, unrecorded call (`grpc.health.v1.Health/Check`, 5 s deadline) | warm up once |
| protocol, call | `header` | metadata; strings accept Gatling EL | none |
| call | `deadline` | time allowed for the whole call or stream | 60 s |
| call (Scala) | `callOptions` | any grpc-java `CallOptions`; a deadline set here wins | `CallOptions.DEFAULT` |
| unary, client stream | `expectStatus`, `saveAs` (Java); `check`, `checkIf`, `extract` (Scala) | checks and saved values | status `OK` |
| server and bidi stream | `expectStatus`, `checkMessage` (Java); `check`, `extract`, `endCheck` (Scala) | checks | status `OK` |

Scala checks: `statusCode`, `statusDescription`, `trailer(key)`, `extract(message => ...)`.

The Java DSL's `grpc(builder)` runs call callbacks directly (`directExecutor`), as the Scala
`managedChannelBuilder` does.

Debug and trace logging of `com.maxoperf.gatling.grpc` prints calls with their metadata and
messages. The values of `authorization`, `proxy-authorization`, `cookie`, `set-cookie` and of any
metadata whose name contains `token`, `secret`, `api-key` or `apikey` are replaced by `<redacted>`,
and of the session only the attribute names are printed. Message contents are printed as they are.

## Differences from phiSgr/gatling-grpc

- Package `com.maxoperf.gatling.grpc`; transport is grpc-java's shaded netty.
- New: `rpc`, `serverStream`, `bidiStream`, `clientStream` named after the method; `deadline`; a
  Java DSL.
- Calls have a 60 s deadline and the warm-up call 5 s; upstream had none.
- A client stream is timed from the start of the call, not from `completeAndWait`.
- Failed message checks fail the stream's sample, and messages start with the status name.
- Credential metadata is redacted in logs.
- Not carried over: the Kotlin DSL, ScalaPB lens helpers, dynamic channels, `target`, throttling
  support, session combiners, event and timestamp extractors, `streamEndLog`, stream `status`
  expressions, `extractMultiple`, `extractIf`, `silent`, `$`, `preSendAction`, `forceParsing`,
  `warmUpCall`.

## Tool versions

| Tool | Tested |
| --- | --- |
| Gatling | 3.9.5 and 3.16.1 |
| Java | 17 (jars target 11) |
| grpc-java, protobuf-java | 1.76.0, 4.36.2 |

## Build and test

`scripts/test.sh gatling/grpc` and `gatling/grpc/build.sh <outdir>` from the repository root; both
need only Docker.

## License and attribution

Apache-2.0. Derived from [gatling-grpc](https://github.com/phiSgr/gatling-grpc) and
[gatling-ext](https://github.com/phiSgr/gatling-ext) by phiSgr, both Apache-2.0; see
[NOTICE](NOTICE).

Gatling is a trademark of Gatling Corp. This plugin is independent and is not endorsed by Gatling Corp.

Run it at scale on [MaxoPerf](https://www.maxoperf.com).
