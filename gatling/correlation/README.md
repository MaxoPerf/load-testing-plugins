# Gatling response correlation

Use a public field from a response body, header or redirect query as a query parameter in a later request. Each virtual user starts each iteration with an empty set of variables. This helper needs no AI service or credentials.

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

## Capture a response header

If the service returns `X-Order-Id: order-123`, replace the `issue` binding above with the following code. The same lookup sends `orderId=order-123`. Header-only extraction skips JSON parsing and works with an empty response body.

```java
var issue = MiniPerfCorrelation.bind(
    http("Issue").get("/issue").check(status().is(200)),
    "{\"extract\":{\"ticket\":{\"header\":\"x-order-id\"}}}");
```

To capture both a response header and a JSON value, pass this JSON as the bindings string to `bind`.

```json
{
  "extract": {
    "ticket": { "header": "x-order-id" },
    "item": ["orders", 0, "id"]
  }
}
```

The check publishes both variables together. If either extraction fails, both variables are cleared and the failure block skips the dependent lookup.

## Capture a redirect query field

If `/issue` returns HTTP 302 with `Location: /done?orderId=A%2B%26%3D+%25`, use this binding in the example above. Keep `.disableFollowRedirect()` on the protocol. Gatling checks the redirect response without visiting its destination.

```java
var issue = MiniPerfCorrelation.bind(
    http("Issue").get("/issue").check(status().is(302)),
    "{\"extract\":{\"ticket\":{\"location\":\"orderId\"}}}");
```

The case-sensitive selector reads the decoded value `A+&= %`. Gatling encodes it once when sending the next lookup. Choose the exact status your endpoint returns from 301, 302, 303, 307 or 308. Use only public identifiers. You can combine this selector with JSON and header bindings in the same extraction check.

- Supply exactly one Location header containing 1–4,096 visible ASCII characters. Spaces, commas, fragments and backslashes are forbidden in the raw value.
- Use a relative path, a query alone or an absolute HTTP or HTTPS URL with the same scheme, host and effective port as the request. Network paths starting with `//` and credentials are rejected.
- The query must contain 1–128 `name=value` pairs separated by `&`. Names follow the identifier rule below and must be unique ignoring case. Every value must decode to 1–4,096 printable ASCII characters. Encode a literal plus as `%2B` because `+` decodes to a space. Invalid escapes or a missing selected field fail extraction.

## Capture a form or text field

For an `application/x-www-form-urlencoded` response containing `orderId=A%2B%26%3D+%25&sku=red`, replace the `issue` binding with this code. The `form` selector reads a URL-encoded response body. It does not parse HTML.

```java
var issue = MiniPerfCorrelation.bind(
    http("Issue").get("/issue").check(status().is(200)),
    "{\"extract\":{\"ticket\":{\"form\":\"orderId\"}}}");
```

For a `text/plain` response with one `name=value` pair per line, use `text`. For example, the following response produces the same ticket value, `A+&= %`.

```text
orderId=A+&= %
sku=red
```

```java
var issue = MiniPerfCorrelation.bind(
    http("Issue").get("/issue").check(status().is(200)),
    "{\"extract\":{\"ticket\":{\"text\":\"orderId\"}}}");
```

- Send exactly one matching `Content-Type` header. Media types are case-insensitive and can include parameters. A missing, different or comma-separated type fails the check.
- Use 1–32,768 ASCII bytes with 1–128 pairs. Each pair splits at the first `=`. Field names follow the identifier rule below. Lookup is case-sensitive, but names must be unique ignoring case. Every value must contain 1–4,096 printable ASCII characters after decoding.
- Form fields use `&` separators and visible ASCII without raw spaces. Percent escapes decode once, and `+` means a space. Encode a literal plus as `%2B` and a literal ampersand as `%26`.
- Text fields preserve spaces, `+`, `%` and `&` literally. LF and CRLF can be mixed. One final newline is optional. Empty lines and stray carriage returns fail the check.
- A malformed field anywhere invalidates the whole capture, including any header or redirect fields in the same binding.

## Binding rules

- `extract` maps each variable to a JSON path or an object with exactly one selector key from `header`, `location`, `form` or `text`.
- For headers, specify only `header` with a lowercase public ID name matching `^x-(?:[a-z][a-z0-9]{0,30}-){1,3}id$`. Matching response names are case-insensitive. Exactly one value must be present, containing 1–4,096 visible ASCII characters with no spaces or commas. Missing or duplicate headers fail the check.
- JSON paths contain 1–16 segments. Use a string for an object key and an integer from 0 to 65,535 for a zero-based array index. Variable names, keys and query parameter names must match `[a-zA-Z_][a-zA-Z0-9_]{0,63}`.
- `["orders",0,"id"]` reads the first order’s ID, equivalent to `$.orders[0].id` in MiniPerf YAML. An empty array, an out-of-range index or an object with a `"0"` key in place of an array fails extraction.
- For JSON extraction, the source body must be a single UTF-8 JSON document up to 32,768 bytes with unique object keys. Each extracted value must be a string of 1–4,096 UTF-8 bytes. A failed extraction discards all the targeted variables.
- `query` maps each parameter to a previously captured variable. Gatling encodes the value. Keep URL encoding enabled, use trusted destinations and avoid redirects.
- Keep the reset before the failure block and keep the global assertions. Reserve the session key `__miniperf_correlation` for the helper.
