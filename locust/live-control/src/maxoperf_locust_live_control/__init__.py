"""Change the user count, pause state and properties of a running Locust test.

Usage from a locustfile::

    import maxoperf_locust_live_control
    maxoperf_locust_live_control.install()   # inert unless MAXOPERF_LIVE_CONTROLS=1
    import maxoperf                          # alias registered by install()

WHY THIS IS A GREENLET AND NOT THE WEB UI
-----------------------------------------
A ``--headless`` run serves no web/REST API. This module therefore works in-process:
``environment.runner.start(user_count, spawn_rate)`` is the same call ``POST /swarm`` makes. It
registers on ``events.init`` and drives that function from a gevent greenlet that watches a runtime
file. A pause is ``start(0)``, not ``stop()``: stopping ends a headless shape run, and the start
that would follow clears every statistic and failure collected so far.

The control is level-triggered. Locust ramps asynchronously, and a ramp sent while users are still
finishing their tasks counts them as running and so is lost. Every poll therefore compares the
wanted user count with what is running, spawning or stopping: no ramp is sent while one drains, it
is sent again until the count matches, and the revision is reported as applied only then. After
``MAX_ATTEMPTS`` ramps without a match it is reported as not applied, and no ramp is sent again until
a revision asks for a different user count or pause state.

The runner is only driven once the test has started (and, on a master, while a worker is
connected); until then the revision stays pending. With a ``LoadTestShape`` the shape owns the user
count, so a revision that asks for a user count or a pause is reported as not applied.

ACTIVATION
----------
``MAXOPERF_LIVE_CONTROLS=1``. With the variable unset ``install()`` returns ``False`` before
importing locust, registers no listener, spawns no greenlet, opens no file and touches no module
namespace.

THE FILE CONTRACT
-----------------
Input  - ``$MAXOPERF_RUNTIME_DIR/runtime.json``. ``revision`` is the first key; the writer must
         replace the file atomically (temp file, fsync, rename).
Output - ``$MAXOPERF_RUNTIME_DIR/locust-control-outcome.json``, written the same atomic way. It
         reports what was actually done to the running Locust, not merely that a file was read.

FAILURE ISOLATION
-----------------
Nothing here may raise into the locustfile or into Locust's event loop, and nothing here may stop
the load. In particular a missing or malformed ``runtime.json`` performs no runner action at all:
reading "0 users" from an unreadable file would silently kill the run. Every unreadable poll keeps
the last values in force and leaves a breadcrumb in ``locust-control.log``.
"""

import json
import logging
import os
import sys
import threading
import time

__version__ = "0.1.0"

# ── names shared with whatever writes runtime.json and reads the outcome ────

MECHANISM = "locust-runner"

LIVE_CONTROLS_ENV_VAR = "MAXOPERF_LIVE_CONTROLS"

RUNTIME_DIR_ENV_VAR = "MAXOPERF_RUNTIME_DIR"

#: Only a fallback: set MAXOPERF_RUNTIME_DIR to a fresh directory for each run.
DEFAULT_RUNTIME_DIR = "/work/artifacts/maxoperf-runtime"

RUNTIME_STATE_FILENAME = "runtime.json"

OUTCOME_FILENAME = "locust-control-outcome.json"

#: Diagnostic breadcrumb trail (ndjson). Read by humans only.
BREADCRUMB_FILENAME = "locust-control.log"

POLL_INTERVAL_ENV_VAR = "MAXOPERF_LIVE_CONTROLS_POLL_MS"
RAMP_SECONDS_ENV_VAR = "MAXOPERF_LIVE_CONTROLS_RAMP_SECONDS"
HTTP_PORT_ENV_VAR = "MAXOPERF_LIVE_CONTROLS_HTTP_PORT"

#: 500 ms. A change should be observable within seconds and the poll is the dominant delay.
DEFAULT_POLL_INTERVAL_MS = 500

#: Seconds over which a VU delta is spread. 1.0 reproduces what `POST /swarm` does (locust's web UI
#: applies the whole delta at the requested rate immediately); raise it for a gentler ramp.
DEFAULT_RAMP_SECONDS = 1.0

#: Locust rejects a non-positive spawn rate, and a rate of 0 would mean "never reach the target".
MIN_SPAWN_RATE = 1.0

#: Ramps sent for one wanted user count before it is reported as not reached, and the least time
#: between two of them (workers report their users to the master with a delay).
MAX_ATTEMPTS = 3
REISSUE_SECONDS = 2.0


# ── the surface a cooperating locustfile reads ──────────────────────────────
#
# `properties` is updated **in place** — the same dict object for the life of the process — so a
# locustfile that did `from maxoperf import properties` at import time keeps seeing live values.
# Rebinding a module-level name would leave every such script frozen on the values that happened to
# be in force when it was imported, which is indistinguishable from "the feature does not work".
properties = {}

#: Last state this process observed, for a script that wants more than properties. Read-only.
state = {
    "revision": 0,
    "virtualUsers": None,
    "throughputRps": None,
    "paused": False,
}


def property(key, default=None):  # noqa: A001 - deliberate: `maxoperf.property("k")` reads best
    """Live value of a runtime property, or ``default``. Never raises."""
    try:
        return properties.get(key, default)
    except Exception:
        return default


# ── environment helpers (pure, unit-tested) ─────────────────────────────────


def _env(env=None):
    return os.environ if env is None else env


def is_enabled(env=None):
    """True iff the renderer wired live controls into this process's environment."""
    try:
        return _env(env).get(LIVE_CONTROLS_ENV_VAR) == "1"
    except Exception:
        return False


def runtime_dir(env=None):
    """The directory ``runtime.json`` is written into for THIS run."""
    try:
        value = (_env(env).get(RUNTIME_DIR_ENV_VAR) or "").strip()
        return value or DEFAULT_RUNTIME_DIR
    except Exception:
        return DEFAULT_RUNTIME_DIR


def poll_interval_seconds(env=None):
    try:
        raw = int(str(_env(env).get(POLL_INTERVAL_ENV_VAR, "")).strip())
        return (raw if raw > 0 else DEFAULT_POLL_INTERVAL_MS) / 1000.0
    except Exception:
        return DEFAULT_POLL_INTERVAL_MS / 1000.0


def ramp_seconds(env=None):
    try:
        raw = float(str(_env(env).get(RAMP_SECONDS_ENV_VAR, "")).strip())
        return raw if raw > 0 else DEFAULT_RAMP_SECONDS
    except Exception:
        return DEFAULT_RAMP_SECONDS


# ── file helpers ────────────────────────────────────────────────────────────


def _write_atomic(path, text):
    """``tmp → fsync → rename``, so a reader never sees a torn document.

    Another process may poll the outcome file while we write it, so a plain ``open(path, "w")`` would
    hand it a truncated document roughly as often as the two collide — and a JSON parse failure
    there reads as "the greenlet did nothing", the one thing this file exists to disprove.
    """
    tmp = "%s.tmp-%d" % (path, os.getpid())
    try:
        directory = os.path.dirname(path)
        if directory:
            os.makedirs(directory, exist_ok=True)
        with open(tmp, "w", encoding="utf-8") as fh:
            fh.write(text)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp, path)
        return True
    except Exception:
        try:
            os.unlink(tmp)
        except Exception:
            pass
        return False


def breadcrumb(directory, stage, detail=""):
    """Append one diagnostic line. Best effort; never raises, never blocks the load."""
    try:
        os.makedirs(directory, exist_ok=True)
        line = json.dumps(
            {
                "t": int(time.time() * 1000),
                "stage": str(stage),
                "detail": str(detail)[:500],
                "pid": os.getpid(),
            }
        )
        with open(os.path.join(directory, BREADCRUMB_FILENAME), "a", encoding="utf-8") as fh:
            fh.write(line + "\n")
    except Exception:
        pass


def read_runtime_state(path):
    """Parse ``runtime.json``, or return ``None``.

    ``None`` means "I do not know the desired state" and is deliberately NOT an empty dict or a
    zeroed snapshot: every caller treats ``None`` as *keep what is in force*. A helper that
    answered ``{"virtualUsers": 0}`` for a missing file would stop the load the first time the
    file had not been written yet: a silent kill that looks successful.
    """
    try:
        with open(path, "r", encoding="utf-8") as fh:
            raw = fh.read()
    except Exception:
        return None
    try:
        parsed = json.loads(raw)
    except Exception:
        return None
    if not isinstance(parsed, dict):
        return None
    if not isinstance(parsed.get("revision"), (int, float)) or isinstance(
        parsed.get("revision"), bool
    ):
        return None
    _note_revision(parsed["revision"])
    return parsed


#: Highest revision this process has read or written; the HTTP writer never goes below it.
_highest_revision = [0]


def _note_revision(revision):
    try:
        _highest_revision[0] = max(_highest_revision[0], int(revision))
    except Exception:
        pass  # NaN or infinity: not a usable revision


# ── the state machine (pure enough to unit-test without gevent or locust) ───


def derive_spawn_rate(current, target, seconds=None, minimum=MIN_SPAWN_RATE):
    """Users/second that moves ``current`` to ``target`` inside ``seconds``.

    Locust's own web UI asks the operator for this number; we derive it from the delta so a small
    correction does not restart the whole population at once and a large one still lands within
    seconds. Never returns 0 — locust rejects a non-positive rate, and a run that silently
    never reaches its new target is worse than one that ramps faster than asked.
    """
    if seconds is None:
        seconds = ramp_seconds()
    try:
        span = float(seconds)
    except Exception:
        span = DEFAULT_RAMP_SECONDS
    if span <= 0:
        span = DEFAULT_RAMP_SECONDS
    try:
        delta = abs(float(target) - float(current or 0))
    except Exception:
        delta = 0.0
    rate = delta / span
    return rate if rate > minimum else float(minimum)


def runner_mode(runner):
    """``'master'`` | ``'worker'`` | ``'local'``.

    Resolved from the class NAME rather than by importing ``locust.runners`` so this module stays
    importable (and unit-testable) in a process with no locust installed. The three class names are
    a locust public API — ``MasterRunner`` / ``WorkerRunner`` / ``LocalRunner``.
    """
    try:
        name = type(runner).__name__
    except Exception:
        return "local"
    if "Worker" in name:
        return "worker"
    if "Master" in name:
        return "master"
    return "local"


class LocustControlGreenlet:
    """Watches ``runtime.json`` and drives ``environment.runner``.

    * ``_applied_revision`` - the last revision reported. It is not acted on again, so users that
      leave later (``StopUser``) are not brought back.
    * ``_target_user_count`` - the last VU count asked for, initialised to the count locust was
      started with. This is what a resume returns to.
    * ``_desired`` - the population that should be running (0 while paused, ``None`` while nothing
      is known). ``_converged`` says whether the runner has been seen to match it.
    """

    def __init__(
        self,
        runner,
        state_path,
        outcome_path=None,
        breadcrumb_dir=None,
        initial_user_count=None,
        mode=None,
        properties_sink=None,
        spawn_seconds=None,
        clock=None,
    ):
        self._runner = runner
        self._state_path = state_path
        self._outcome_path = outcome_path
        self._breadcrumb_dir = breadcrumb_dir
        self._mode = mode if mode is not None else runner_mode(runner)
        self._properties = properties if properties_sink is None else properties_sink
        self._spawn_seconds = spawn_seconds
        self._clock = clock if clock is not None else (lambda: int(time.time() * 1000))
        self._applied_revision = 0
        self._target_user_count = initial_user_count
        self._running_user_count = initial_user_count
        self._paused = False
        self._desired = initial_user_count
        self._converged = True
        self._seen_revision = 0
        self._action = None
        self._spawn_rate = None
        self._attempts = 0
        self._issued_at = 0.0
        self._gave_up = False
        self._request = None  # (virtualUsers, paused) of the last revision taken
        self._pending_revision = 0
        self._unreported_properties = False
        self._stop = threading.Event()
        self._greenlet = None

    # -- introspection used by the tests and by the breadcrumbs --------------
    #
    # Plain methods, not `@property` descriptors: this module deliberately defines a module-level
    # function called `property()` (the `maxoperf.property("k")` read surface a cooperating
    # locustfile uses), which shadows the builtin inside this file. A `@property` decorator here
    # would silently resolve to that function and produce a broken class.

    def mode(self):
        return self._mode

    def applied_revision(self):
        return self._applied_revision

    def target_user_count(self):
        return self._target_user_count

    def is_paused(self):
        return self._paused

    # -- lifecycle ----------------------------------------------------------

    def start(self, interval_seconds=None):
        """Spawn the watcher. Returns the greenlet (or the fallback thread)."""
        interval = poll_interval_seconds() if interval_seconds is None else interval_seconds
        self._greenlet = _spawn(lambda: self._loop(interval))
        return self._greenlet

    def stop(self):
        self._stop.set()

    def _loop(self, interval):
        while not self._stop.is_set():
            try:
                self.poll_once()
            except Exception as exc:  # pragma: no cover - poll_once is already total
                self._breadcrumb("poll_failed", exc)
            _sleep(interval)

    # -- the state machine --------------------------------------------------

    def poll_once(self):
        """One tick. Returns a dict describing what happened; never raises.

        Return shapes (all have ``status``):
          ``{"status": "unreadable"}``   — missing/malformed file; nothing touched
          ``{"status": "unchanged"}``    — revision not advanced; nothing touched
          ``{"status": "pending"}``      — not reached yet; looked at again, no outcome
          ``{"status": "applied", ...}`` — the revision was acted on
          ``{"status": "failed", ...}``  — the runner call raised; recorded, load left alone
        """
        snapshot = read_runtime_state(self._state_path)
        if snapshot is None:
            self._breadcrumb("runtime_state_unreadable", self._state_path)
            return {"status": "unreadable"}

        revision = int(snapshot.get("revision") or 0)
        if revision <= self._applied_revision:
            return {"status": "unchanged", "revision": revision}

        # Properties first, and unconditionally: a worker process runs the USER code, so it must see
        # live property values even though it must never drive the population (the master does).
        changed_properties = self._apply_properties(snapshot.get("properties"))
        state["revision"] = revision
        state["virtualUsers"] = snapshot.get("virtualUsers")
        state["throughputRps"] = snapshot.get("throughputRps")
        state["paused"] = bool(snapshot.get("paused", False))

        if self._mode == "worker":
            # A WorkerRunner has no independent population: `runner.start()` on a worker fights the
            # master's spawn plan. The master applies the same revision from the same file.
            self._applied_revision = revision
            self._breadcrumb("worker_properties_applied", "revision=%d" % revision)
            return {
                "status": "applied",
                "revision": revision,
                "mode": self._mode,
                "actions": ["properties"] if changed_properties else [],
                "properties": len(self._properties),
            }

        target_users = _coerce_user_count(snapshot.get("virtualUsers"))
        if target_users is not None:
            self._target_user_count = target_users
        paused = bool(snapshot.get("paused", False))

        self._unreported_properties = self._unreported_properties or changed_properties
        try:
            if getattr(getattr(self._runner, "environment", None), "shape_class", None) is not None:
                return self._report_shape(revision, snapshot.get("virtualUsers"), paused)
            if revision != self._seen_revision:
                self._seen_revision = revision
                self._want(target_users, paused)
            if self._converged:
                verdict = "converged"
            else:
                verdict = "kept" if self._gave_up else self._reconcile()
        except Exception as exc:
            # The engine refused. Record it so the outcome file carries the reason instead of the
            # revision silently never being applied, and do NOT advance `_applied_revision`, so the
            # next tick retries.
            return self._report(revision, "%s: %s" % (type(exc).__name__, exc))

        if verdict == "pending":
            if self._pending_revision != revision:
                self._pending_revision = revision
                self._breadcrumb("pending", "revision=%d: waiting for the runner" % revision)
            return {"status": "pending", "revision": revision}

        self._applied_revision = revision
        error = None
        self._gave_up = verdict in ("give_up", "kept")
        if verdict == "kept":  # nothing new was asked of the population: report what runs
            return self._report(revision, None, getattr(self._runner, "user_count", None))
        if verdict == "give_up":
            error = "locust runs %s users instead of %s after %d ramps" % (
                getattr(self._runner, "user_count", None), self._desired, self._attempts,
            )
        else:
            self._converged = True
            if self._desired and not self._paused:
                self._running_user_count = self._desired
        return self._report(revision, error)

    def _want(self, users, paused):
        """Take the population a new revision asks for."""
        if paused:
            desired = 0
        elif self._paused:
            desired = self._resume_target()
        elif self._target_user_count is not None:
            desired = self._target_user_count
        else:
            desired = self._desired
        retry = self._gave_up and (users, paused) != self._request
        self._request = (users, paused)
        if desired != self._desired or retry:  # a new request gets new attempts
            self._action = "stop" if paused else "resume" if self._paused else "start"
            self._converged = False
            self._attempts, self._issued_at, self._gave_up = 0, 0.0, False
            self._spawn_rate = None
        self._desired, self._paused = desired, paused

    def _reconcile(self):
        """Compare the runner with ``_desired``: ``converged``, ``pending`` or ``give_up``.

        Sends a ramp when needed. Never while users are draining: Locust would count them as
        running, spawn nothing, and then let them leave.
        """
        # Driving a runner that has not started would be undone by Locust's own start (or silently
        # ignored by a master without workers).
        if not self._runner_ready() or self._draining() or self._master_dispatching():
            return "pending"
        if getattr(self._runner, "target_user_count", None) == self._desired:
            if self._ramping():
                return "pending"
            if self._matches():
                return "converged"
            if time.monotonic() - self._issued_at < REISSUE_SECONDS:
                return "pending"
        if self._attempts >= MAX_ATTEMPTS:
            return "give_up"
        current = getattr(self._runner, "target_user_count", None)
        if self._paused and current:
            self._running_user_count = current  # the count a resume returns to
        self._spawn_rate = derive_spawn_rate(
            getattr(self._runner, "user_count", 0), self._desired, self._spawn_seconds
        )
        # `start(0)` rather than `stop()` for a pause: see the module doc.
        self._runner.start(user_count=self._desired, spawn_rate=self._spawn_rate)
        self._attempts += 1
        self._issued_at = time.monotonic()
        done = not (self._ramping() or self._draining()) and self._matches()
        return "converged" if done else "pending"

    def _matches(self):
        return (
            getattr(self._runner, "target_user_count", None) == self._desired
            and getattr(self._runner, "user_count", None) == self._desired
        )

    def _ramping(self):
        greenlet = getattr(self._runner, "spawning_greenlet", None)
        return greenlet is not None and not greenlet.ready()

    def _master_dispatching(self):
        """True while a master is still sending a ramp (usually Locust's own initial one).

        Its ramps share one generator: a second ``start()`` raises "generator already executing"
        in both and fails the run.
        """
        dispatcher = getattr(self._runner, "_users_dispatcher", None)
        return (
            self._mode == "master"
            and getattr(dispatcher, "dispatch_in_progress", False)
            and not getattr(self._runner, "spawning_completed", True)
        )

    def _draining(self):
        """True while users asked to stop are still running."""
        if self._mode == "master":
            # a worker stays "spawning" until its stopped users are gone
            return bool(getattr(getattr(self._runner, "clients", None), "spawning", None))
        return any(
            getattr(greenlet.args[0], "_state", None) == "stopping"
            for greenlet in list(getattr(self._runner, "user_greenlets", ()))
            if greenlet.args
        )

    def _report(self, revision, error, running=None):
        if running is not None:  # no ramp belongs to this revision
            self._action, self._attempts, self._spawn_rate = None, 0, None
        actions = ["properties"] if self._unreported_properties else []
        if self._attempts or (error and self._action):
            actions.append(self._action)
        count = running
        if count is None:
            count = (
                self._running_user_count
                if self._paused or self._desired is None
                else self._desired
            )
        outcome = self._outcome(
            revision, error, actions, count, self._spawn_rate, self._paused
        )
        self._write_outcome(outcome)
        if error:
            self._breadcrumb("apply_failed", error)
            return {"status": "failed", **outcome}
        self._unreported_properties = False
        self._action, self._attempts, self._spawn_rate = None, 0, None
        self._breadcrumb("applied", "revision=%d actions=%s" % (revision, ",".join(actions)))
        return {"status": "applied", **outcome}

    def _report_shape(self, revision, users, paused):
        """A LoadTestShape owns the population: say so instead of pretending or ending the run."""
        refused = paused or _coerce_user_count(users) is not None
        error = (
            "a LoadTestShape controls the user count: virtualUsers and paused are not applied"
            if refused
            else None
        )
        self._applied_revision = revision  # permanent for this run: nothing to retry
        actions = ["properties"] if self._unreported_properties else []
        self._unreported_properties = False
        outcome = self._outcome(
            revision, error, actions,
            getattr(self._runner, "target_user_count", None), None, False,
        )
        self._write_outcome(outcome)
        self._breadcrumb("shape_refused" if refused else "applied", "revision=%d" % revision)
        return {"status": "failed" if refused else "applied", **outcome}

    def _outcome(self, revision, error, actions, user_count, spawn_rate, paused):
        return {
            "revision": revision,
            "applied": error is None,
            "error": error,
            "mechanism": MECHANISM,
            "mode": self._mode,
            "actions": actions,
            "userCount": user_count,
            "spawnRate": spawn_rate,
            "paused": paused,
            "properties": len(self._properties),
            "observedAtUnixMs": self._clock(),
            "pid": os.getpid(),
        }

    # -- helpers ------------------------------------------------------------

    def _runner_ready(self):
        """True once Locust's own start has happened and, on a master, a worker can take users."""
        if getattr(self._runner, "state", None) not in ("spawning", "running"):
            return False
        if self._mode != "master":
            return True
        clients = self._runner.clients
        return bool(clients.ready or clients.spawning or clients.running)

    def _resume_target(self):
        """The count a resume goes back to: last requested, else the start-time count, else 1.

        Never 0 — resuming into no load is indistinguishable from staying paused, and the operator
        who pressed resume would see success for a run that is still doing nothing.
        """
        for candidate in (self._target_user_count, self._running_user_count):
            if candidate:
                return candidate
        return 1

    def _apply_properties(self, incoming):
        """Replace the shared dict's CONTENTS (never rebind it). Returns True when it changed.

        ``runtime.json`` carries the merged desired state, so its ``properties`` map
        is authoritative in full — a key the operator removed must disappear here too, which an
        ``update()``-only merge would keep alive forever.
        """
        if not isinstance(incoming, dict):
            return False
        clean = {}
        for key, value in incoming.items():
            try:
                clean[str(key)] = value if isinstance(value, str) else json.dumps(value)
            except Exception:
                clean[str(key)] = str(value)
        if clean == self._properties:
            return False
        self._properties.clear()
        self._properties.update(clean)
        return True

    def _write_outcome(self, outcome):
        if not self._outcome_path:
            return
        _write_atomic(self._outcome_path, json.dumps(outcome) + "\n")

    def _breadcrumb(self, stage, detail=""):
        if self._breadcrumb_dir:
            breadcrumb(self._breadcrumb_dir, stage, detail)


def _coerce_user_count(value):
    """A non-negative int, or ``None`` for "not specified"."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    try:
        count = int(value)
    except Exception:
        return None
    return count if count >= 0 else None


# ── gevent plumbing ─────────────────────────────────────────────────────────


def _spawn(fn):
    """gevent greenlet inside locust; a daemon thread anywhere else.

    Locust monkey-patches the stdlib with gevent before anything else runs, so inside a real locust
    process ``gevent.spawn`` is the correct (and only cooperative) way to run alongside the users.
    The thread fallback exists so this module can be imported and driven by the unit tests in a
    plain CPython process with no gevent installed — it is never the path taken in production.
    """
    try:
        import gevent

        return gevent.spawn(fn)
    except Exception:
        thread = threading.Thread(target=fn, name="maxoperf-locust-control", daemon=True)
        thread.start()
        return thread


def _sleep(seconds):
    try:
        import gevent

        gevent.sleep(seconds)
    except Exception:
        time.sleep(seconds)


# ── installation ────────────────────────────────────────────────────────────

_INSTALLED = [False]
_CONTROLLERS = []


def initial_user_count(environment):
    """VU count locust was started with, or ``None``. Never raises.

    Read from ``parsed_options.num_users`` first (what the operator asked for) and from the
    runner's own target second, because at ``events.init`` time the runner has not spawned anything
    yet and its counters are all zero.
    """
    try:
        options = getattr(environment, "parsed_options", None)
        count = _coerce_user_count(getattr(options, "num_users", None))
        if count:
            return count
    except Exception:
        pass
    try:
        runner = getattr(environment, "runner", None)
        count = _coerce_user_count(getattr(runner, "target_user_count", None))
        # A ZERO here is "nothing has spawned yet" (this runs at `events.init`), not "the operator
        # asked for no users". Reporting it as a known count would make a later resume return to 0.
        return count if count else None
    except Exception:
        return None


def start_controller(environment, env=None, directory=None):
    """Attach a control greenlet to a live locust ``Environment``. Returns it, or ``None``."""
    runner = getattr(environment, "runner", None)
    if runner is None:
        return None
    directory = runtime_dir(env) if directory is None else directory
    mode = runner_mode(runner)
    controller = LocustControlGreenlet(
        runner=runner,
        state_path=os.path.join(directory, RUNTIME_STATE_FILENAME),
        # Only the lifecycle owner reports. A worker writing the same file would race the master and
        # the file would reflect whichever process wrote last, while it is the only record that the
        # change reached the load.
        outcome_path=(
            os.path.join(directory, OUTCOME_FILENAME) if mode != "worker" else None
        ),
        breadcrumb_dir=directory,
        initial_user_count=initial_user_count(environment),
        mode=mode,
    )
    controller.start()
    _CONTROLLERS.append(controller)
    try:
        _keep_statistics(environment)
    except Exception as exc:
        breadcrumb(directory, "reset_stats_listener_failed", exc)
    if mode != "worker" and _env(env).get(HTTP_PORT_ENV_VAR):
        _start_http(environment, env, directory)
    try:
        environment.events.quitting.add_listener(lambda **_kwargs: controller.stop())
    except Exception:
        # A locust build without `quitting` just means the greenlet dies with the process; it is a
        # daemon either way, so this can never hold a run open.
        pass
    breadcrumb(
        directory,
        "installed",
        "mode=%s initial_users=%s" % (mode, controller.target_user_count()),
    )
    return controller


def _keep_statistics(environment):
    """``--reset-stats`` resets after every ramp, in every process: keep it to the first one.

    A live change must not throw the results away. The user's setting comes back with each new test.
    A ``LoadTestShape`` is never driven from here, so its runs are left alone.
    """
    if not getattr(environment, "reset_stats", False) or getattr(environment, "shape_class", None):
        return
    wanted = environment.reset_stats

    def first_ramp_done(**_kwargs):  # Locust's own reset listener was added earlier and has run
        environment.reset_stats = False

    def new_test(**_kwargs):
        environment.reset_stats = wanted

    environment.events.spawning_complete.add_listener(first_ramp_done)
    environment.events.test_start.add_listener(new_test)


def _start_http(environment, env, directory):
    """Optional HTTP writer of ``runtime.json``. Any failure is logged; the test continues."""
    try:
        from ._http import start_endpoint

        server = start_endpoint(directory, _env(env))
        if server is not None:
            environment.events.quitting.add_listener(lambda **_kwargs: server.stop(timeout=1))
    except Exception as exc:
        logging.getLogger(__name__).error(
            "live controls HTTP endpoint failed to start: %s: %s", type(exc).__name__, exc
        )


def install(env=None):
    """Register the ``@events.init`` listener. Returns True iff it was registered.

    Inert and side-effect free when ``MAXOPERF_LIVE_CONTROLS`` is not ``1``: the locust import is
    deliberately AFTER the flag check so a non-locust process pays nothing and an environment
    without locust does not even attempt the import.
    """
    if not is_enabled(env):
        return False
    if _INSTALLED[0]:
        return True
    try:
        from locust import events
    except Exception:
        # Not a locust process: nothing to control.
        return False
    _INSTALLED[0] = True

    # `import maxoperf` in a cooperating locustfile resolves to THIS module, so the documented
    # `maxoperf.properties` / `maxoperf.property("k")` surface needs no file called `maxoperf.py`
    # squatting on PYTHONPATH for every Python process in the image. `setdefault` never displaces a
    # real package of that name.
    try:
        sys.modules.setdefault("maxoperf", sys.modules[__name__])
    except Exception:
        pass

    def _on_init(environment, **_kwargs):
        try:
            start_controller(environment, env=env)
        except Exception as exc:
            breadcrumb(runtime_dir(env), "start_controller_failed", exc)

    try:
        events.init.add_listener(_on_init)
    except Exception as exc:
        _INSTALLED[0] = False
        breadcrumb(runtime_dir(env), "add_listener_failed", exc)
        return False
    return True
