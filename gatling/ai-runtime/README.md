# Runtime API assertions for Gatling

Send a completed HTTP response to a local MiniPerf runtime bridge for a reviewed assertion. Gatling issues the application request once. An asynchronous Java action waits for the decision before it advances that user. Bridge calls use a separate HTTP client and never appear as application requests in Gatling statistics.

This example targets the Gatling **3.13.5 Java DSL** with JDK 21. The action uses Gatling internals, so verify compatibility again before changing Gatling versions. Ordinary HTTP status checks can run on their own without this plugin or an AI provider.

## Build and install

Run these commands from the repository root with Docker and Bash.

```bash
scripts/test.sh gatling/ai-runtime
gatling/ai-runtime/build.sh "$PWD/dist"
```

Extract the generated `gatling-ai-runtime-<version>.tar.gz` into an empty directory. It contains the generator, README, license, bridge specification and a sample `MiniPerfRuntime.java` for step `delivery` with a 10,000 ms decision timeout. Copy the Java file to the simulation's `src/test/java` directory. Both Java files in this example use the default package. Compile them together on the Gatling classpath.

## Check a delivery response

Use a local fixture that serves `GET http://127.0.0.1:8080/orders/42` and returns HTTP 200 with a public JSON body, for example `{"delivery":"tomorrow"}`. Configure the host to authorize the scenario `Orders` and step `delivery` with a reviewed instruction such as “Does this order include a delivery date?” Allow two decisions for the run and two for the user.

Save this as `DeliverySimulation.java` beside the sample plugin.

```java
import io.gatling.javaapi.core.Simulation;
import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;

public class DeliverySimulation extends Simulation {
  {
    var delivery = MiniPerfRuntime.evaluate("delivery", "iteration",
        http("Read order").get("/orders/42").check(status().is(200)));
    var orders = scenario("Orders").repeat(2, "iteration").on(delivery.exitHereIfFailed());
    setUp(orders.injectOpen(atOnceUsers(1)))
        .protocols(http.baseUrl("http://127.0.0.1:8080")
            .disableWarmUp().disableCaching().disableFollowRedirect())
        .assertions(global().failedRequests().count().is(0L),
                    global().allRequests().count().is(2L));
  }
}
```

Start the bridge before running Gatling. Have its host pass `MINIPERF_RUNTIME_PORT` and `MINIPERF_RUNTIME_TOKEN` to the Gatling process for this run only. The port belongs to the bridge on `127.0.0.1`, separate from the application on port 8080. Keep credentials, provider configuration and assertion instructions on the host. Never put a provider key in the simulation. The bridge can share response evidence with its configured provider, so review the target and data before enabling this step.

Choose the bridge protocol on the host before launching Gatling. Leave `MINIPERF_RUNTIME_PROTOCOL` unset or set it to `1` for the original `POST /evaluate` endpoint. Set it to `2` only with a bridge that supports `POST /v2/evaluate`. An empty or unknown version stops startup.

In version 2, the plugin generates a fresh 32-character lowercase hexadecimal `X-MiniPerf-Attempt` header for every observation, including each check of a shared response. The bridge must echo the exact value in a single response header and return HTTP 200 with only `{"outcome":"pass"}` or `{"outcome":"fail"}`. A missing, duplicate or mismatched echo fails the evaluation. The plugin never falls back to version 1. Keep attempt headers out of logs.

With a Gatling Maven project, run this command in the bridge-authorized environment.

```bash
mvn gatling:test -Dgatling.simulationClass=DeliverySimulation
```

On success, expect two application requests and two decisions, with iteration numbers 0 and 1. The counter name passed to `evaluate` must match the one in `repeat`. A failed HTTP status consumes no AI call. The native assertions fail the run on a request failure or incomplete request count. A failed runtime assertion, unsafe observation, invalid bridge response or timeout stops the simulation with a failure. Do not retry an uncertain decision automatically.

## Generate a different step list

For another plan, use the included TypeScript generator from the extracted directory with Node.js 22.12 or later. This command creates a new file and refuses to overwrite an existing one.

```bash
mkdir -p custom
node --experimental-strip-types --input-type=module <<'JS'
import { writeFileSync } from 'node:fs';
import { gatlingRuntimePlugin } from './plugin.ts';
writeFileSync('custom/MiniPerfRuntime.java',
  gatlingRuntimePlugin(['delivery', 'price'], 10000), {flag: 'wx'});
JS
```

Replace the sample Java plugin with the generated file. To check the same response twice, pass `java.util.List.of("delivery", "price")` as the first argument of `evaluate`. Authorize both IDs on the host and budget four calls for the two iterations. Checks run in list order and stop at the first failure. Each ID must be unique within the user iteration. The generator accepts timeouts of 1–120,000 ms per decision.

Use UTF-8 text or JSON responses no larger than 32 KiB. The plugin sends the scenario, Gatling user ID, iteration, step ID, status and body. It checks for echoed credentials and omits request and response headers. These checks cannot identify every sensitive value. Use public fixture data and keep Java HTTP client debug logging disabled.

## Select a reviewed path

For a control plan, generate the runtime with `gatlingRuntimePlugin([], 10000, {}, true)`. The first argument lists any legacy assertion IDs that share the plan. Set `MINIPERF_RUNTIME_PROTOCOL` to `3` and supply the port and token from a host supporting `aiControlV1`. The [bridge specification](../../specs/ai-runtime.md) describes the frames. A version 1 or 2 host cannot run this simulation.

For example, authorize the path `steps[1]` with the question “Has this order shipped?” and review both destinations. This example uses one user and one iteration. Add the following chain inside a simulation with the same base URL and HTTP protocol settings as the delivery example.

```java
var order = MiniPerfRuntime.capture(http("order").get("/orders/42").check(status().is(202)));
var flow = exec(order)
    .exec(MiniPerfRuntime.begin("shipping", "steps[1]", 0L, ""))
    .exec(MiniPerfRuntime.observe(""))
    .doIfOrElse(MiniPerfRuntime::selected)
      .then(http("receipt").get("/orders/42/receipt"))
      .orElse(http("review").get("/orders/42/review"))
    .exec(MiniPerfRuntime.end("if", "", "then,else"));
var orders = scenario("Orders").exec(MiniPerfRuntime.handshake())
    .exec(s -> s.set("__miniperf_control_user", 1L))
    .repeat(1, "iteration").on(exec(MiniPerfRuntime::reset)
        .exitBlockOnFail().on(flow).exec(MiniPerfRuntime.finish()));
```

A successful false decision sends only the order and review requests. The host acknowledges the observation before Gatling issues the review request. The terminal records the skipped `then` arm. Each session needs a unique positive user number. The plugin converts the zero-based iteration counter to a one-based control coordinate. For multiple users, assign each its own number before the repeat. A malformed decision, a missing acknowledgement or a failed terminal stops the simulation. Keep the port and token in the process environment and use only approved public response data.

## Pre-request authorization and compiled control

For hosted runtime request steps, the generated simulation places `MiniPerfRuntime.authorize(step, method, url, status)` before the reviewed HTTP action. Use protocol 2 for standalone plans, or protocol 3 for a reviewed control plan; preserve the generated parameters and ordering. The separate bridge action is not an application request in Gatling statistics. Failure stops execution before the request.

The host authorizes each selected request occurrence before sending it; skipped branches issue no authorization or application request. Runtime requests require an explicitly authorized local provider and budget, and cannot be exported to a portable or standalone file.

The [runtime specification](../../specs/ai-runtime.md#authorize-a-request-before-sending-it) defines the one-use grant, exact reply and failure rules, and the restrictions on retries and other request features. Compiled control predicates evaluate fresh evidence without a provider call; mixed plans still require a provider and budget for live decisions. Control acknowledgements and terminal receipts remain mandatory. Never retry a dropped bridge response.
