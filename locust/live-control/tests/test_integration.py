"""Real ``locust --headless`` processes."""

import contextlib
import http.client
import json
import os
import signal
import socket
import subprocess
import sys
import time
import zipfile
from pathlib import Path

import pytest

PLUGIN_DIR = Path(__file__).resolve().parents[1]

LOCUSTFILE = '''
import os

import gevent

import maxoperf_locust_live_control

maxoperf_locust_live_control.install()

import maxoperf
from locust import User, constant, events, task

LIVE = set()


def log_path():  # per call: with --processes the workers fork after this file is imported
    return os.path.join(os.environ["MAXOPERF_RUNTIME_DIR"], "live-%d.log" % os.getpid())


class Sleeper(User):
    wait_time = constant(0)

    def on_start(self):
        LIVE.add(self)

    def on_stop(self):
        LIVE.discard(self)

    @task
    def sleep(self):
        gevent.sleep(float(os.environ.get("TASK_SECONDS", "0.05")))
        events.request.fire(request_type="T", name="sleep", response_time=50,
                            response_length=0, exception=None, context={})
        with open(log_path() + ".greeting", "w") as fh:
            fh.write(maxoperf.property("greeting", "none"))


@events.init.add_listener
def watch(environment, **kwargs):
    def loop():
        while True:
            with open(log_path(), "a") as fh:
                fh.write("%d\\n" % len(LIVE))
            gevent.sleep(0.1)

    gevent.spawn(loop)
'''


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_for(check, seconds, what):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        try:
            last = check()
            if last:
                return last
        except (OSError, ValueError, KeyError, IndexError) as exc:
            last = exc
        time.sleep(0.1)
    raise AssertionError("timed out waiting for %s (last: %r)" % (what, last))


def request(port, method="GET", body=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        conn.request(method, "/state", json.dumps(body) if body else None,
                     {"Content-Type": "application/json"})
        response = conn.getresponse()
        data = json.loads(response.read())
        assert response.status == 200, data
        return data
    finally:
        conn.close()


class Locust:
    def __init__(self, tmp_path, *args, port=None, runtime=None, extra="", env_extra=None):
        self.runtime = runtime or tmp_path / "runtime"
        self.runtime.mkdir(exist_ok=True)
        script = tmp_path / "locustfile.py"
        script.write_text(LOCUSTFILE + extra)
        self.port = port or free_port()
        self.output = tmp_path / "locust.out"
        env = {
            **os.environ,
            "MAXOPERF_LIVE_CONTROLS": "1",
            "MAXOPERF_RUNTIME_DIR": str(self.runtime),
            "MAXOPERF_LIVE_CONTROLS_POLL_MS": "100",
            "MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(self.port),
            **(env_extra or {}),
        }
        with open(self.output, "w") as out:
            self.process = subprocess.Popen(
                [sys.executable, "-m", "locust", "-f", str(script), "--headless", "-u", "2",
                 "-r", "10", *args],
                env=env, stdout=out, stderr=subprocess.STDOUT, start_new_session=True,
            )

    def outcome(self):
        return json.loads((self.runtime / "locust-control-outcome.json").read_text())

    def live_users(self):
        return sum(
            int(path.read_text().split()[-1]) for path in self.runtime.glob("live-*.log")
        )

    def text(self):
        return self.output.read_text()

    def finish(self, timeout=40):
        code = self.process.wait(timeout=timeout)
        return code, self.text()


@contextlib.contextmanager
def locust(tmp_path, *args, **kwargs):
    run = Locust(tmp_path, *args, **kwargs)
    try:
        yield run
    except BaseException:
        print(run.text())
        raise
    finally:
        if run.process.poll() is None:
            os.killpg(run.process.pid, signal.SIGKILL)
            run.process.wait()


def applied(run, revision, seconds=5, **expected):
    def check():
        outcome = run.outcome()
        if outcome["revision"] == revision and all(outcome[k] == v for k, v in expected.items()):
            return outcome

    return wait_for(check, seconds, "outcome of revision %d %r" % (revision, expected))


def test_standalone(tmp_path):
    with locust(tmp_path) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 2, 10, "2 users")

        revision = request(run.port, "PATCH", {"virtualUsers": 6})["revision"]
        applied(run, revision, userCount=6, applied=True, mode="local")
        wait_for(lambda: run.live_users() == 6, 5, "6 users")

        revision = request(run.port, "PATCH", {"paused": True})["revision"]
        applied(run, revision, paused=True)
        wait_for(lambda: run.live_users() == 0, 5, "0 users")

        revision = request(run.port, "PATCH", {"paused": False})["revision"]
        applied(run, revision, paused=False, userCount=6)
        wait_for(lambda: run.live_users() == 6, 5, "6 users again")

        request(run.port, "PATCH", {"properties": {"greeting": "hi"}})
        wait_for(
            lambda: [p.read_text() for p in run.runtime.glob("*.greeting")] == ["hi"], 5, "property"
        )
        run.process.send_signal(signal.SIGINT)
        code, output = run.finish()
        assert code == 0, output


def test_processes(tmp_path):
    with locust(tmp_path, "--processes", "2") as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 2, 15, "2 users on the workers")

        revision = request(run.port, "PATCH", {"virtualUsers": 6})["revision"]
        applied(run, revision, userCount=6, mode="master")
        wait_for(lambda: run.live_users() == 6, 5, "6 users")

        os.killpg(run.process.pid, signal.SIGINT)
        _, output = run.finish()
        assert output.count("HTTP endpoint listening") == 1, output
        assert "HTTP endpoint not started" not in output
        assert "failed to start" not in output


def run_to_completion(tmp_path, **kwargs):
    with locust(tmp_path, "-t", "3s", **kwargs) as run:
        code, output = run.finish()
    assert code == 0, output
    assert any(
        line.split()[:2] == ["T", "sleep"] and int(line.split()[2].split("(")[0]) > 0
        for line in output.splitlines() if len(line.split()) > 2
    ), output
    return output


def test_busy_port(tmp_path):
    with socket.socket() as busy:
        busy.bind(("127.0.0.1", 0))
        busy.listen()
        output = run_to_completion(tmp_path, port=busy.getsockname()[1])
    assert output.count("HTTP endpoint not started") == 1, output


def preset(tmp_path, **state):
    """A runtime directory whose state file exists before Locust starts."""
    runtime = tmp_path / "runtime"
    runtime.mkdir()
    (runtime / "runtime.json").write_text(json.dumps({"revision": 1, **state}))
    return runtime


def holds(run, users, seconds):
    time.sleep(seconds)
    assert run.live_users() == users, run.text()


def test_externally_managed_marker(tmp_path):
    runtime = preset(tmp_path, virtualUsers=4)
    (runtime / "externally-managed").touch()
    with locust(tmp_path, runtime=runtime) as run:  # the file reader keeps working
        applied(run, 1, userCount=4, applied=True)
        wait_for(lambda: run.live_users() == 4, 5, "4 users")
        output = run.text()
    assert output.count("externally managed") == 1, output
    assert "listening on" not in output


# a slow test_start keeps the runner not yet started while the state file is already there
SLOW_START = """

@events.test_start.add_listener
def slow_start(**kwargs):
    gevent.sleep(2)
"""


@pytest.mark.parametrize("state,users", [({"virtualUsers": 6}, 6), ({"paused": True}, 0)])
def test_revision_present_at_startup_survives_the_initial_start(tmp_path, state, users):
    with locust(tmp_path, runtime=preset(tmp_path, **state), extra=SLOW_START) as run:
        wait_for(lambda: run.outcome()["applied"], 15, "outcome")
        holds(run, users, 4)


def test_master_keeps_the_revision_pending_until_a_worker_is_ready(tmp_path):
    runtime = preset(tmp_path, virtualUsers=6)
    master_port = str(free_port())
    with locust(tmp_path, "--master", "--master-bind-port", master_port, runtime=runtime) as master:
        wait_for(lambda: request(master.port), 20, "endpoint")
        time.sleep(1.5)
        assert not (runtime / "locust-control-outcome.json").exists(), master.outcome()
        worker = subprocess.Popen(
            [sys.executable, "-m", "locust", "-f", str(tmp_path / "locustfile.py"), "--worker",
             "--master-port", master_port],
            env={**os.environ, "MAXOPERF_LIVE_CONTROLS": "1", "MAXOPERF_RUNTIME_DIR": str(runtime)},
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            outcome = wait_for(master.outcome, 20, "outcome")
            assert outcome["applied"] and outcome["userCount"] == 6, outcome
            wait_for(lambda: master.live_users() == 6, 10, "6 users on the worker")
        finally:
            worker.kill()
            worker.wait()


# users sit in a 4 s task and may finish it (--stop-timeout): a pause takes seconds to drain
DRAINING = {"args": ("--stop-timeout", "10"), "env_extra": {"TASK_SECONDS": "4"}}
MODES = [("--processes", "2"), ()]


@pytest.mark.parametrize("mode", MODES)
def test_resume_while_the_pause_is_still_draining(tmp_path, mode):
    with locust(tmp_path, *mode, *DRAINING["args"], env_extra=DRAINING["env_extra"]) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 2, 15, "2 users")
        time.sleep(0.5)
        request(run.port, "PATCH", {"paused": True})
        time.sleep(1)
        assert run.live_users() == 2  # still draining
        revision = request(run.port, "PATCH", {"paused": False})["revision"]
        applied(run, revision, seconds=20, applied=True, paused=False, userCount=2)
        # the master reports worker users on a heartbeat, so the count settles after the resume applies
        wait_for(lambda: run.live_users() == 2, 10, "2 users after the resume")
        holds(run, 2, 6)


@pytest.mark.parametrize("mode", MODES)
def test_rapid_pause_resume_and_changes_end_at_the_last_request(tmp_path, mode):
    with locust(tmp_path, *mode, *DRAINING["args"], env_extra=DRAINING["env_extra"]) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 2, 15, "2 users")
        for patch in ({"virtualUsers": 6}, {"paused": True}, {"paused": False},
                      {"virtualUsers": 1}, {"paused": True}, {"virtualUsers": 5},
                      {"paused": False}, {"virtualUsers": 3}):
            revision = request(run.port, "PATCH", patch)["revision"]
            time.sleep(0.3)
        applied(run, revision, seconds=30, applied=True, paused=False, userCount=3)
        wait_for(lambda: run.live_users() == 3, 5, "3 users")
        holds(run, 3, 6)


def test_master_change_during_the_initial_ramp(tmp_path):
    slow = {"MAXOPERF_LIVE_CONTROLS_RAMP_SECONDS": "4"}  # the change takes several batches too
    with locust(tmp_path, "--processes", "2", "-u", "40", "-r", "3", env_extra=slow) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() >= 6, 15, "the ramp")
        revision = request(run.port, "PATCH", {"virtualUsers": 15})["revision"]
        applied(run, revision, seconds=30, applied=True, userCount=15)
        wait_for(lambda: run.live_users() == 15, 5, "15 users")
        holds(run, 15, 3)
        os.killpg(run.process.pid, signal.SIGINT)
        code, output = run.finish()
    assert code == 0 and "already executing" not in output, output


# every user leaves after its first task, so no user count can be reached
LEAVING = """

from locust.exception import StopUser


def leave(self):
    with open(log_path() + ".spawned", "a") as fh:
        fh.write("x")
    raise StopUser()


Sleeper.tasks = [leave]
"""


def test_property_change_after_giving_up_sends_no_ramp(tmp_path):
    def spawned():
        return sum(len(p.read_text()) for p in run.runtime.glob("*.spawned"))

    with locust(tmp_path, extra=LEAVING) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: spawned() == 2, 10, "the first users")
        revision = request(run.port, "PATCH", {"virtualUsers": 5})["revision"]
        applied(run, revision, seconds=30, applied=False)
        before = spawned()
        revision = request(run.port, "PATCH", {"properties": {"greeting": "hi"}})["revision"]
        applied(run, revision, applied=True, error=None, userCount=0, actions=["properties"],
                properties=1)
        time.sleep(3)
        assert spawned() == before, run.text()


SHAPE = """

from locust import LoadTestShape


class Shape(LoadTestShape):
    def tick(self):
        return (3, 10) if self.get_run_time() < 16 else None
"""


def test_load_test_shape_keeps_control(tmp_path):
    with locust(tmp_path, extra=SHAPE) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 3, 10, "3 users")
        for patch in ({"paused": True}, {"paused": False, "virtualUsers": 9}):
            revision = request(run.port, "PATCH", patch)["revision"]
            outcome = applied(run, revision, applied=False, paused=False)
            assert "LoadTestShape" in outcome["error"]
            holds(run, 3, 2)
            assert run.process.poll() is None
        # the same request again is refused again; so is anything while the file still asks for it
        for patch in ({"virtualUsers": 9}, {"properties": {"greeting": "hi"}}):
            revision = request(run.port, "PATCH", patch)["revision"]
            applied(run, revision, applied=False)
        revision = request(run.port, "PATCH", {"virtualUsers": None})["revision"]
        applied(run, revision, applied=True, error=None)
        code, output = run.finish()  # the shape ends the run itself
    assert code == 0, output


# one failed request and one task exception, early in the run, on a worker or standalone process
FAILING = """

@events.test_start.add_listener
def one_failure(environment, **kwargs):
    if type(environment.runner).__name__ == "MasterRunner":
        return

    def fire():
        gevent.sleep(1)
        try:
            os.close(os.open(os.path.join(os.environ["MAXOPERF_RUNTIME_DIR"], "boomed"),
                             os.O_CREAT | os.O_EXCL))
        except FileExistsError:
            return
        environment.events.request.fire(request_type="T", name="boom", response_time=1,
                                        response_length=0, exception=ValueError("early"))

    gevent.spawn(fire)
"""


def counted(output, name):
    """Request count of ``name`` in the last statistics table that lists it."""
    rows = [line.split() for line in output.splitlines() if line.split()[:2] == ["T", name]]
    counts = [row[2] for row in rows if len(row) > 3 and "(" in row[3]]
    return int(counts[-1]) if counts else 0


@pytest.mark.parametrize("args", [(), ("--reset-stats",), ("--processes", "2")])
def test_pause_and_resume_keep_statistics_and_failures(tmp_path, args):
    with locust(tmp_path, *args, extra=FAILING) as run:
        wait_for(lambda: request(run.port), 20, "endpoint")
        wait_for(lambda: run.live_users() == 2, 15, "2 users")
        time.sleep(4.5)  # past the failure; workers report every 3 s
        revision = request(run.port, "PATCH", {"paused": True})["revision"]
        applied(run, revision, applied=True, paused=True)
        wait_for(lambda: run.live_users() == 0, 10, "0 users")
        holds(run, 0, 6)
        assert run.process.poll() is None, run.text()
        before = counted(run.text(), "sleep")  # the periodic table, printed while paused
        revision = request(run.port, "PATCH", {"paused": False})["revision"]
        applied(run, revision, applied=True, paused=False, userCount=2)
        wait_for(lambda: run.live_users() == 2, 10, "2 users again")
        time.sleep(1)  # shorter than the first phase: cleared statistics cannot reach `before`
        run.process.send_signal(signal.SIGINT)  # the master collects the workers' last reports
        code, output = run.finish()
    assert code == 1, output
    assert counted(output, "boom") == 1, output
    assert before > 0 and counted(output, "sleep") > before, output


def test_built_wheel(tmp_path):
    dist = tmp_path / "dist"
    subprocess.run([str(PLUGIN_DIR / "build.sh"), str(dist)], check=True, timeout=100)
    wheel, = dist.glob("*.whl")
    assert len(list(dist.glob("*.tar.gz"))) == 1
    names = zipfile.ZipFile(wheel).namelist()
    info = "maxoperf_locust_live_control-0.1.0.dist-info/"
    assert sorted(n for n in names if not n.startswith(info)) == [
        "maxoperf_locust_live_control/__init__.py",
        "maxoperf_locust_live_control/_http.py",
    ]
    assert info + "licenses/LICENSE" in names

    venv = tmp_path / "venv"
    subprocess.run([sys.executable, "-m", "venv", str(venv)], check=True, timeout=60)
    python = str(venv / "bin" / "python")
    pip = [python, "-m", "pip", "install", "-q", "--disable-pip-version-check"]
    subprocess.run([*pip, "--no-deps", str(wheel)], check=True, timeout=60)
    # imports with neither Locust nor gevent installed
    subprocess.run(
        [python, "-c", "import maxoperf_locust_live_control as m; assert m.__version__ == '0.1.0'"],
        check=True, timeout=30, cwd=tmp_path,
    )
    locust_version = subprocess.check_output(
        [sys.executable, "-c", "import locust; print(locust.__version__)"], text=True, timeout=60
    ).strip()
    subprocess.run([*pip, str(wheel), "locust==" + locust_version], check=True, timeout=100)
    runtime = tmp_path / "runtime"
    runtime.mkdir()
    port = free_port()
    done = subprocess.run(
        [str(venv / "bin" / "locust"), "-f", str(PLUGIN_DIR / "examples" / "locustfile.py"),
         "--headless", "-u", "1", "-t", "5s", "-H", "http://127.0.0.1:%d" % port,
         "--exit-code-on-error", "0"],
        env={**os.environ, "MAXOPERF_LIVE_CONTROLS": "1", "MAXOPERF_RUNTIME_DIR": str(runtime),
             "MAXOPERF_LIVE_CONTROLS_HTTP_PORT": str(port)},
        capture_output=True, text=True, timeout=60, cwd=tmp_path,
    )
    assert done.returncode == 0, done.stderr
    assert "HTTP endpoint listening" in done.stderr, done.stderr
