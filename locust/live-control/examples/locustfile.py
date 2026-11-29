"""Run:

    export MAXOPERF_LIVE_CONTROLS=1 MAXOPERF_RUNTIME_DIR=$(mktemp -d)
    export MAXOPERF_LIVE_CONTROLS_HTTP_PORT=8099
    locust -f examples/locustfile.py --headless -u 2 -r 2 -H http://localhost:8080

Then, from another shell:

    curl -X PATCH http://127.0.0.1:8099/state -H 'Content-Type: application/json' \\
      -d '{"virtualUsers": 10, "properties": {"path": "/health"}}'
"""

import maxoperf_locust_live_control

maxoperf_locust_live_control.install()  # before `import maxoperf`

from locust import HttpUser, constant, task  # noqa: E402

try:
    import maxoperf  # noqa: E402
except ImportError:  # MAXOPERF_LIVE_CONTROLS is not 1: static values only
    maxoperf = None


class Visitor(HttpUser):
    wait_time = constant(1)

    @task
    def visit(self):
        path = maxoperf.property("path", "/") if maxoperf else "/"
        self.client.get(path, name="visit")
