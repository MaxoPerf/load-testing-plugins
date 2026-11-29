# MaxoPerf load-testing plugins

Apache-2.0 plugins for Apache JMeter, k6, Gatling and Locust. They work without
MaxoPerf: no telemetry, no phone-home.

| Directory | Plugin |
| --- | --- |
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

Each directory has its own README with install steps, an example and the supported
tool versions. Downloads are attached to this repository's GitHub releases, with
`SHA256SUMS`.

Shared contracts are in [`specs/`](specs); the mock server every plugin is tested
against is in [`testkit/`](testkit).

To run these tools at scale, see [MaxoPerf](https://www.maxoperf.com).

Licensed under [Apache-2.0](LICENSE); see [NOTICE](NOTICE).
