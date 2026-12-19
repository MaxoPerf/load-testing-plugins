# MaxoPerf load-testing plugins

Apache-2.0 plugins for Apache JMeter, k6, Gatling, Locust, Selenium and Playwright. They work without
MaxoPerf: no telemetry, no phone-home.

| Directory | Plugin |
| --- | --- |
| [`k6/correlation`](k6/correlation) | Reuse rotating JSON fields and public response IDs in k6 query parameters |
| [`jmeter/correlation`](jmeter/correlation) | Reuse rotating JSON fields and public response IDs in JMeter query parameters |
| [`locust/correlation`](locust/correlation) | Reuse rotating JSON fields and public response IDs in Locust query parameters |
| [`gatling/correlation`](gatling/correlation) | Reuse rotating JSON fields and public response IDs in Gatling query parameters |
| [`k6/ai-runtime`](k6/ai-runtime) | Check HTTP responses through a local AI runtime in k6 |
| [`k6-browser/ai-runtime`](k6-browser/ai-runtime) | Browser control generator for k6; qualification pending |
| [`selenium/ai-runtime`](selenium/ai-runtime) | Browser control generator for Selenium; qualification pending |
| [`playwright/ai-runtime`](playwright/ai-runtime) | Browser control generator for Playwright; qualification pending |
| [`jmeter/ai-runtime`](jmeter/ai-runtime) | Check HTTP responses through a local AI runtime in JMeter |
| [`locust/ai-runtime`](locust/ai-runtime) | Check HTTP responses through a local AI runtime in Locust |
| [`gatling/ai-runtime`](gatling/ai-runtime) | Check HTTP responses through a local AI runtime in Gatling |
| [`locust/live-control`](locust/live-control) | Change users, pause state and properties of a running test, for Locust |
| [`gatling/live-control`](gatling/live-control) | Change users, throughput and properties of a running test, for Gatling |
| [`locust/llm`](locust/llm) | LLM streaming (TTFT, tokens) for Locust |
| [`k6/llm`](k6/llm) | LLM streaming for k6 |
| [`jmeter/llm`](jmeter/llm) | LLM streaming for Apache JMeter |
| [`gatling/llm`](gatling/llm) | LLM streaming for Gatling |
| [`jmeter/oauth2`](jmeter/oauth2) | OAuth2 flows for Apache JMeter |
| [`k6/oauth2`](k6/oauth2) | OAuth2 flows for k6 |
| [`locust/grpc`](locust/grpc) | gRPC for Locust |
| [`gatling/grpc`](gatling/grpc) | gRPC for Gatling |

The [runtime bridge contract](specs/ai-runtime.md) explains how to use your own host, control costs and protect response data. Use [automatic correlation](specs/correlation.md) for recording comparison, optional AI recommendations and deterministic replay. MiniPerf bundles the generators for both features. Change the source here first, then sync the copies in MiniPerf.

Each directory has its own README with install steps, an example and the supported
tool versions. Downloads are attached to this repository's GitHub releases, with
`SHA256SUMS`.

Shared contracts are in [`specs/`](specs); the mock server every plugin is tested
against is in [`testkit/`](testkit).

To run these tools at scale, see [MaxoPerf](https://www.maxoperf.com).

Licensed under [Apache-2.0](LICENSE); see [NOTICE](NOTICE).
