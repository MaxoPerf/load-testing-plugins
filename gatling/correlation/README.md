# Gatling response correlation

Use a JSON string from one response as a query parameter in a later request. Each virtual user starts each iteration with an empty set of variables. This helper needs no AI service or credentials.

## Prepare the helper

From the repository root with Docker installed, run the following commands.

```sh
gatling/correlation/test.sh
gatling/correlation/build.sh "$PWD/dist"
```

Extract `MiniPerfCorrelation.java` from the generated `gatling-correlation-<version>.tar.gz` into an empty working directory. The generator in `plugin.ts` also exports `gatlingCorrelationPlugin()`, which returns the same Java source.

## Run a native example

Use JDK 21 and Gatling 3.13.5. Point `CP` at the Gatling Java dependencies, including the transitive dependencies of `io.gatling.highcharts:gatling-charts-highcharts:3.13.5`. For example, in a Gatling Maven project run `mvn dependency:build-classpath -Dmdep.outputFile=cp.txt` and export `CP="$(cat cp.txt)"` before returning to the working directory.

Start a local service on port 8080 with two endpoints. Have `GET /issue` return HTTP 200 and JSON such as `{"orders":[{"id":"a&b +1"}]}`. Have `GET /lookup` return HTTP 200 when its decoded `orderId` matches an issued value. Save the following class beside the helper as `CorrelationSimulation.java`.

```java
import io.gatling.javaapi.core.Simulation;
import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;

public class CorrelationSimulation extends Simulation {
  {
    var issue = MiniPerfCorrelation.bind(
        http("Issue").get("/issue").check(status().is(200)),
        "{\"extract\":{\"ticket\":[\"orders\",0,\"id\"]}}");
    var lookup = MiniPerfCorrelation.bind(
        http("Lookup").get("/lookup").check(status().is(200)),
        "{\"query\":{\"orderId\":\"ticket\"}}");
    var users = scenario("Orders").repeat(2).on(
        exec(s -> MiniPerfCorrelation.reset(s.markAsSucceeded()))
            .exitBlockOnFail().on(exec(issue).exec(lookup)));
    setUp(users.injectOpen(atOnceUsers(2)))
        .protocols(http.baseUrl("http://127.0.0.1:8080")
            .disableWarmUp().disableCaching().disableFollowRedirect())
        .assertions(global().failedRequests().count().is(0L),
            global().allRequests().count().is(8L));
  }
}
```

Gatling debug logs can contain resolved URLs. Disable these logs before launching. Use only non-sensitive identifiers because proxies and the destination service can also log query strings.

```sh
echo '<configuration><root level="OFF"/></configuration>' > logback.xml
javac --release 11 -encoding UTF-8 -cp "$CP" *.java
java -Dgatling.data.enableAnalytics=false -Dlogback.configurationFile=logback.xml \
  --add-opens=java.base/java.lang=ALL-UNNAMED -cp ".:$CP" \
  io.gatling.app.Gatling -s CorrelationSimulation -nr -rf "$PWD/results"
```

A successful run records eight requests across two users and two iterations. Return an empty ID once to verify that the extraction check fails, the dependent lookup is skipped and the simulation exits unsuccessfully even if the next iteration succeeds.

## Binding rules

- `extract` maps each variable to a path of 1–16 segments. Use a string for an object key and an integer from 0 to 65,535 for a zero-based array index. Variable names, keys and query parameter names must match `[a-zA-Z_][a-zA-Z0-9_]{0,63}`.
- `["orders",0,"id"]` reads the first order’s ID, equivalent to `$.orders[0].id` in MiniPerf YAML. An empty array, an out-of-range index or an object with a `"0"` key in place of an array fails extraction.
- The source body must be a single UTF-8 JSON document up to 32,768 bytes with unique object keys. Each extracted value must be a string of 1–4,096 UTF-8 bytes. A failed extraction discards all the targeted variables.
- `query` maps each parameter to a previously captured variable. Gatling encodes the value. Keep URL encoding enabled, use trusted destinations and avoid redirects.
- Keep the reset before the failure block and keep the global assertions. Reserve the session key `__miniperf_correlation` for the helper.
