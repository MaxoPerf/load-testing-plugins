# maxoperf-locust-grpc

Load-test gRPC services with Locust. Subclass `GrpcUser`, call your generated stubs as usual, and get
per-method statistics. All four call types, TLS and mTLS, metadata and deadlines. No telemetry; it
talks only to the server you give it.

## Install

```bash
pip install https://github.com/MaxoPerf/load-testing-plugins/releases/download/locust-grpc-v0.1.0/maxoperf_locust_grpc-0.1.0-py3-none-any.whl
```

## Stubs

Generate them from your `.proto` files and keep them next to the locustfile:

```bash
pip install grpcio-tools
python -m grpc_tools.protoc -I . --python_out=. --grpc_python_out=. echo.proto
```

The `grpcio` and `protobuf` versions that run the test must not be older than the `grpcio-tools` that
generated the stubs.

## Example

```python
from maxoperf_locust_grpc import GrpcUser  # before any gRPC channel is created

from locust import task

import echo_pb2
import echo_pb2_grpc


class EchoUser(GrpcUser):
    host = "localhost:50051"  # host:port, or --host
    stub_class = echo_pb2_grpc.EchoStub  # available as self.stub

    @task
    def calls(self):
        self.stub.Unary(echo_pb2.EchoRequest(message="hi"), metadata=(("x-id", "1"),))
        for reply in self.stub.ServerStream(echo_pb2.EchoRequest(count=3), timeout=5):
            pass
        self.stub.ClientStream(echo_pb2.EchoRequest(message=m) for m in "ab")
        list(self.stub.BidiStream(iter([echo_pb2.EchoRequest(message="a")])))
```

[`examples/`](examples/) holds a runnable script, its `.proto` and `generate.sh`.

Importing the module calls `grpc.experimental.gevent.init_gevent()`. Without it a blocking gRPC call
freezes every user, so import the plugin before creating any channel, and never create one at
locustfile level before that import.

## Attributes

| Attribute | Default | Meaning |
| --- | --- | --- |
| `host` | `--host` | `host:port`, without a scheme |
| `stub_class` | none | generated stub class, created as `self.stub`; build further stubs on `self.channel` |
| `secure` | `False` | TLS with the system root certificates |
| `ca_cert` | none | PEM path of the CA that signed the server certificate; implies TLS |
| `client_cert`, `client_key` | none | PEM paths for mutual TLS, both or neither; implies TLS |
| `metadata` | `()` | `(key, value)` pairs sent with every call; a per-call key replaces the same default key |
| `deadline` | `60.0` | seconds, for calls that pass no `timeout` |
| `channel_options` | `()` | extra gRPC channel arguments |

Each user has its own channel and connection. gRPC honours the `http_proxy`, `https_proxy` and
`no_proxy` environment variables.

If you override `on_stop`, call `super().on_stop()`. It closes the channel and keeps calls cut off by
the end of the test out of the statistics.

## What is recorded

One sample per call, a whole stream included, of type `grpc`, named `/package.Service/Method`.

- Response time runs from the start of the call to its final status. For streams it includes the time
  your script takes to consume the replies; a stream you never consume ends at the deadline.
- Response size is the reply message size for calls with a single reply, `0` for response streams.
- A status other than `OK` is a failure whose text is the status code name only (status details can
  echo secrets). Your task still gets the usual `grpc.RpcError`.
- A call your script cancels with `cancel()`, and a call cut off because the user is stopping, is not
  recorded. A `CANCELLED` status your script did not ask for (sent by the server) is a failure.
- `StopUser` raised by a `request` listener stops the user. For a response stream or a future it takes
  effect at the user's next call (if that is a stream or a future again, when its result is read).

An unreachable server, a missing or rejected client certificate, and an untrusted server certificate
all show as `UNAVAILABLE`. An exception inside a request iterator shows as `UNKNOWN`.

Server reflection, `grpc.aio` and per-message samples are not supported.

## No server at hand

[`tests/inproc_echo_locustfile.py`](tests/inproc_echo_locustfile.py) runs an echo server and its users
in one `locust` process, for demos and smoke tests with at most about 20 users.

## Versions

| Python | Locust |
| --- | --- |
| 3.11 | 2.47.0 |
| 3.13 | latest 2.x |

Requires `locust>=2.38` and `grpcio>=1.60`; the two rows above are what is tested, with the latest
`grpcio`.

## More

Run it at scale on [MaxoPerf](https://www.maxoperf.com).

Apache-2.0. Locust and gRPC are trademarks of their owners; this plugin is independent and not
endorsed by them.
