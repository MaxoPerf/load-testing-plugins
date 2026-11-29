# The live-control state machine, driven with a fake runner: every assertion reads the state the
# fake runner would be in, so a controller that called the right method and discarded the result
# still fails.
#
#   1. change detection            - a new `revision` reaches `runner.start()`.
#   2. no-op on unchanged revision - polling twice a second must not re-ramp the population.
#   3. pause/resume                - resume returns to the last requested count, never 0 and never
#                                    the start-time count once the operator has moved it.
#   4. missing / malformed file    - no runner call at all.
#   5. inert when the env var is unset.

import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

import maxoperf_locust_live_control as mlc


# ── fakes ───────────────────────────────────────────────────────────────────
#
# The class NAMES matter: `runner_mode()` resolves master/worker/local from the class name so the
# module stays importable without locust. These names are locust's real public runner classes.


class LocalRunner(object):
    """Remembers what it was told, the way a real runner's population would."""

    def __init__(self, target_user_count=0):
        self.target_user_count = target_user_count
        self.user_count = target_user_count
        self.starts = []
        self.stops = 0
        self.raise_on_start = None
        self.state = "running"

    def start(self, user_count, spawn_rate):
        if self.raise_on_start:
            raise RuntimeError(self.raise_on_start)
        self.starts.append((user_count, spawn_rate))
        self.target_user_count = user_count
        self.user_count = user_count

    def stop(self):
        self.stops += 1
        self.user_count = 0


class MasterRunner(LocalRunner):
    clients = type("Clients", (), {"ready": ["w1"], "spawning": [], "running": []})()


class WorkerRunner(LocalRunner):
    pass


class _FakeEvent(object):
    def __init__(self):
        self.listeners = []

    def add_listener(self, fn):
        self.listeners.append(fn)
        return fn


class _FakeEnvironment(object):
    def __init__(self, runner, num_users=None):
        self.runner = runner
        self.parsed_options = type("Opts", (), {"num_users": num_users})()
        self.events = type("Events", (), {"quitting": _FakeEvent()})()


def _write_state(directory, revision, **fields):
    """Write a runtime.json in its documented shape (revision first)."""
    doc = {
        "revision": revision,
        "updatedAtUnixMs": 1,
        "properties": fields.get("properties", {}),
        "virtualUsers": fields.get("virtualUsers", None),
        "throughputRps": fields.get("throughputRps", None),
        "paused": fields.get("paused", False),
        "files": fields.get("files", []),
    }
    path = os.path.join(directory, mlc.RUNTIME_STATE_FILENAME)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(json.dumps(doc))
    return path


def _controller(directory, runner, initial=None, sink=None):
    return mlc.LocustControlGreenlet(
        runner=runner,
        state_path=os.path.join(directory, mlc.RUNTIME_STATE_FILENAME),
        outcome_path=os.path.join(directory, mlc.OUTCOME_FILENAME),
        breadcrumb_dir=directory,
        initial_user_count=initial,
        properties_sink={} if sink is None else sink,
        spawn_seconds=1.0,
    )


def _read_outcome(directory):
    with open(os.path.join(directory, mlc.OUTCOME_FILENAME), "r", encoding="utf-8") as fh:
        return json.loads(fh.read())


class AliasTest(unittest.TestCase):
    def test_alias_after_install(self):
        events = mock.Mock()
        with mock.patch.dict(sys.modules, {"locust": mock.Mock(events=events)}):
            sys.modules.pop("maxoperf", None)
            with mock.patch.object(mlc, "_INSTALLED", [False]):
                self.assertTrue(mlc.install({"MAXOPERF_LIVE_CONTROLS": "1"}))
                self.assertTrue(mlc.install({"MAXOPERF_LIVE_CONTROLS": "1"}))
            import maxoperf

            self.assertIs(maxoperf.properties, mlc.properties)
            self.assertEqual(maxoperf.property("absent", "d"), "d")
            self.assertIs(maxoperf.state, mlc.state)
        events.init.add_listener.assert_called_once()


# ── activation ──────────────────────────────────────────────────────────────


class ActivationTest(unittest.TestCase):
    """Unset MAXOPERF_LIVE_CONTROLS means the module does nothing at all."""

    def test_is_enabled_only_for_exactly_one(self):
        self.assertFalse(mlc.is_enabled({}))
        self.assertFalse(mlc.is_enabled({"MAXOPERF_LIVE_CONTROLS": ""}))
        self.assertFalse(mlc.is_enabled({"MAXOPERF_LIVE_CONTROLS": "0"}))
        self.assertFalse(mlc.is_enabled({"MAXOPERF_LIVE_CONTROLS": "true"}))
        self.assertTrue(mlc.is_enabled({"MAXOPERF_LIVE_CONTROLS": "1"}))

    def test_install_is_inert_and_registers_nothing_when_unset(self):
        # The env var is the whole switch. install() must return False BEFORE importing locust, so
        # a run with no live controls neither imports locust machinery nor touches sys.modules.
        before = "maxoperf" in sys.modules
        self.assertFalse(mlc.install({}))
        self.assertFalse(mlc.install({"MAXOPERF_LIVE_CONTROLS": "0"}))
        self.assertEqual("maxoperf" in sys.modules, before)

    def test_install_does_not_raise_when_locust_is_absent(self):
        # Enabled, but locust cannot be imported (None in sys.modules makes the import fail).
        # The honest answer is False, never an exception into the host process.
        with mock.patch.dict(sys.modules, {"locust": None}):
            self.assertFalse(mlc.install({"MAXOPERF_LIVE_CONTROLS": "1"}))

    def test_runtime_dir_prefers_the_env_var(self):
        self.assertEqual(mlc.runtime_dir({}), mlc.DEFAULT_RUNTIME_DIR)
        self.assertEqual(mlc.runtime_dir({"MAXOPERF_RUNTIME_DIR": "  "}), mlc.DEFAULT_RUNTIME_DIR)
        self.assertEqual(mlc.runtime_dir({"MAXOPERF_RUNTIME_DIR": "/x/y"}), "/x/y")

    def test_the_file_and_env_names_are_fixed(self):
        # Writers of runtime.json depend on these exact strings.
        self.assertEqual(mlc.DEFAULT_RUNTIME_DIR, "/work/artifacts/maxoperf-runtime")
        self.assertEqual(mlc.RUNTIME_STATE_FILENAME, "runtime.json")
        self.assertEqual(mlc.OUTCOME_FILENAME, "locust-control-outcome.json")
        self.assertEqual(mlc.LIVE_CONTROLS_ENV_VAR, "MAXOPERF_LIVE_CONTROLS")
        self.assertEqual(mlc.RUNTIME_DIR_ENV_VAR, "MAXOPERF_RUNTIME_DIR")


# ── pure helpers ────────────────────────────────────────────────────────────


class ReadRuntimeStateTest(unittest.TestCase):
    """Unreadable state is None, never a zeroed snapshot."""

    def test_missing_file_is_none_not_zero(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = mlc.read_runtime_state(os.path.join(tmp, "nope.json"))
            self.assertIsNone(state)
            # The distinction that matters: `None` is falsy AND is not a dict with a 0 in it, so
            # no caller can accidentally read a user count of zero out of a missing file.
            self.assertNotEqual(state, {})
            self.assertNotEqual(state, {"virtualUsers": 0})

    def test_malformed_json_is_none(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "runtime.json")
            with open(path, "w", encoding="utf-8") as fh:
                fh.write('{"revision": 3, "virtualUs')  # torn write
            self.assertIsNone(mlc.read_runtime_state(path))

    def test_non_object_and_missing_revision_are_none(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "runtime.json")
            for body in ("[]", '"x"', "{}", '{"revision": "3"}', '{"revision": true}'):
                with open(path, "w", encoding="utf-8") as fh:
                    fh.write(body)
                self.assertIsNone(mlc.read_runtime_state(path), body)

    def test_valid_document_parses(self):
        with tempfile.TemporaryDirectory() as tmp:
            _write_state(tmp, 4, virtualUsers=12)
            state = mlc.read_runtime_state(os.path.join(tmp, "runtime.json"))
            self.assertEqual(state["revision"], 4)
            self.assertEqual(state["virtualUsers"], 12)


class SpawnRateTest(unittest.TestCase):
    def test_delta_is_spread_over_the_ramp_window(self):
        self.assertEqual(mlc.derive_spawn_rate(10, 40, seconds=1.0), 30.0)
        self.assertEqual(mlc.derive_spawn_rate(10, 40, seconds=3.0), 10.0)

    def test_never_returns_zero_or_negative(self):
        # locust rejects a non-positive spawn rate, and a rate of 0 means "never arrive".
        self.assertGreaterEqual(mlc.derive_spawn_rate(10, 10, seconds=1.0), mlc.MIN_SPAWN_RATE)
        self.assertGreaterEqual(mlc.derive_spawn_rate(40, 10, seconds=1.0), mlc.MIN_SPAWN_RATE)
        self.assertGreater(mlc.derive_spawn_rate(0, 0, seconds=0), 0)

    def test_a_decrease_uses_the_absolute_delta(self):
        self.assertEqual(mlc.derive_spawn_rate(50, 10, seconds=2.0), 20.0)

    def test_junk_inputs_never_raise(self):
        self.assertGreater(mlc.derive_spawn_rate(None, None, seconds=None), 0)
        self.assertGreater(mlc.derive_spawn_rate("x", "y", seconds="z"), 0)


class RunnerModeTest(unittest.TestCase):
    def test_resolves_master_worker_and_local(self):
        self.assertEqual(mlc.runner_mode(MasterRunner()), "master")
        self.assertEqual(mlc.runner_mode(WorkerRunner()), "worker")
        self.assertEqual(mlc.runner_mode(LocalRunner()), "local")
        self.assertEqual(mlc.runner_mode(None), "local")


class InitialUserCountTest(unittest.TestCase):
    def test_prefers_parsed_options_then_the_runner_target(self):
        self.assertEqual(mlc.initial_user_count(_FakeEnvironment(LocalRunner(), 10)), 10)
        self.assertEqual(mlc.initial_user_count(_FakeEnvironment(LocalRunner(7), None)), 7)
        self.assertIsNone(mlc.initial_user_count(_FakeEnvironment(LocalRunner(0), None)))

    def test_never_raises_on_a_bare_object(self):
        self.assertIsNone(mlc.initial_user_count(object()))


# ── the state machine ───────────────────────────────────────────────────────


class ChangeDetectionTest(unittest.TestCase):
    def test_a_new_revision_reaches_runner_start(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, virtualUsers=40)
            result = controller.poll_once()
            self.assertEqual(result["status"], "applied")
            self.assertEqual(runner.starts, [(40, 30.0)])
            self.assertEqual(runner.target_user_count, 40)

    def test_no_op_on_an_unchanged_revision(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, virtualUsers=40)
            controller.poll_once()
            for _ in range(5):
                self.assertEqual(controller.poll_once()["status"], "unchanged")
            # One start for one revision — not one per poll tick.
            self.assertEqual(len(runner.starts), 1)

    def test_a_stale_or_rolled_back_revision_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 5, virtualUsers=40)
            controller.poll_once()
            _write_state(tmp, 3, virtualUsers=99)
            self.assertEqual(controller.poll_once()["status"], "unchanged")
            self.assertEqual(runner.target_user_count, 40)

    def test_a_properties_only_revision_never_restarts_the_population(self):
        # The merged runtime.json carries `virtualUsers: null` until a VU revision lands. Seeding
        # the running count with locust's start-time count is what stops that null (and the
        # first properties revision) from re-issuing start() at a count already in force.
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(25)
            controller = _controller(tmp, runner, initial=25)
            _write_state(tmp, 1, properties={"flag": "v2"})
            result = controller.poll_once()
            self.assertEqual(result["status"], "applied")
            self.assertEqual(runner.starts, [])
            self.assertEqual(runner.stops, 0)
            self.assertEqual(result["actions"], ["properties"])

    def test_the_same_vu_count_twice_does_not_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, virtualUsers=40)
            controller.poll_once()
            _write_state(tmp, 2, virtualUsers=40, properties={"a": "b"})
            controller.poll_once()
            self.assertEqual(len(runner.starts), 1)


class PauseResumeTest(unittest.TestCase):
    def test_pause_stops_and_resume_returns_to_the_last_requested_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)

            _write_state(tmp, 1, virtualUsers=40)
            controller.poll_once()

            _write_state(tmp, 2, virtualUsers=40, paused=True)
            controller.poll_once()
            self.assertEqual((runner.starts[-1][0], runner.stops), (0, 0))
            self.assertTrue(controller.is_paused())

            _write_state(tmp, 3, virtualUsers=40, paused=False)
            controller.poll_once()
            # NOT 0 (that would resume into no load) and NOT 10 (the start-time count, which would
            # silently undo the operator's 40).
            self.assertEqual(runner.starts[-1][0], 40)
            self.assertFalse(controller.is_paused())

    def test_resume_without_any_prior_vu_change_uses_the_start_time_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(12)
            controller = _controller(tmp, runner, initial=12)
            _write_state(tmp, 1, paused=True)
            controller.poll_once()
            _write_state(tmp, 2, paused=False)
            controller.poll_once()
            self.assertEqual(runner.starts[-1][0], 12)

    def test_resume_never_starts_at_zero_even_with_no_known_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(0)
            controller = _controller(tmp, runner, initial=None)
            _write_state(tmp, 1, paused=True)
            controller.poll_once()
            _write_state(tmp, 2, paused=False)
            controller.poll_once()
            self.assertGreaterEqual(runner.starts[-1][0], 1)

    def test_repeated_pause_revisions_stop_only_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, paused=True)
            controller.poll_once()
            _write_state(tmp, 2, paused=True, properties={"k": "v"})
            controller.poll_once()
            self.assertEqual([users for users, _ in runner.starts], [0])


class NotReadyTest(unittest.TestCase):
    """The runner is not driven before it can really take the change."""

    def assert_pending_then_applied(self, runner, make_ready):
        with tempfile.TemporaryDirectory() as tmp:
            controller = _controller(tmp, runner, initial=2)
            _write_state(tmp, 1, virtualUsers=40, properties={"a": "b"})
            self.assertEqual(controller.poll_once()["status"], "pending")
            self.assertEqual(controller.poll_once()["status"], "pending")
            self.assertEqual((runner.starts, controller.applied_revision()), ([], 0))
            self.assertFalse(os.path.exists(os.path.join(tmp, mlc.OUTCOME_FILENAME)))
            make_ready()
            self.assertEqual(controller.poll_once()["actions"], ["properties", "start"])
            self.assertEqual(runner.starts[0][0], 40)

    def test_before_the_initial_start(self):
        runner = LocalRunner(0)
        runner.state = "ready"
        self.assert_pending_then_applied(runner, lambda: setattr(runner, "state", "spawning"))

    def test_master_without_workers(self):
        runner = MasterRunner(2)
        runner.clients = type("Clients", (), {"ready": [], "spawning": [], "running": []})()
        self.assert_pending_then_applied(runner, lambda: runner.clients.ready.append("w1"))


class AsyncRunner(LocalRunner):
    """Like Locust: start() returns before the population has moved; the test moves it."""

    spawning_greenlet = None

    def __init__(self, users):
        super().__init__(users)
        self.user_greenlets = []
        self.environment = None

    def start(self, user_count, spawn_rate):
        self.starts.append((user_count, spawn_rate))
        self.target_user_count = user_count

    def drain(self, count):
        """`count` users asked to stop and still finishing their task."""
        user = type("U", (), {"_state": "stopping"})()
        self.user_greenlets = [type("G", (), {"args": (user,)})() for _ in range(count)]
        self.user_count = count


class ConvergenceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        patcher = mock.patch.object(mlc, "REISSUE_SECONDS", 0)
        patcher.start()
        self.addCleanup(patcher.stop)

    def poll(self, controller, revision=None, **state):
        if revision:
            _write_state(self.tmp, revision, **state)
        return controller.poll_once()["status"]

    def users(self, runner):
        return [users for users, _ in runner.starts]

    def test_no_ramp_while_users_drain_and_applied_only_when_the_count_matches(self):
        runner = AsyncRunner(4)
        controller = _controller(self.tmp, runner, initial=4)
        self.assertEqual(self.poll(controller, 1, paused=True), "pending")
        runner.drain(4)
        self.assertEqual(self.poll(controller, 2), "pending")  # resume during the drain
        self.assertEqual(self.poll(controller), "pending")
        self.assertEqual(self.users(runner), [0])
        self.assertFalse(os.path.exists(os.path.join(self.tmp, mlc.OUTCOME_FILENAME)))
        runner.drain(0)  # the drained users are gone
        self.assertEqual(self.poll(controller), "pending")
        self.assertEqual(self.users(runner), [0, 4])
        runner.user_count = 4
        self.assertEqual(self.poll(controller), "applied")
        outcome = _read_outcome(self.tmp)
        self.assertEqual((outcome["revision"], outcome["applied"], outcome["userCount"]),
                         (2, True, 4))
        self.assertEqual(outcome["actions"], ["resume"])

    def test_a_ramp_in_progress_is_waited_for_and_superseded_only_by_a_new_target(self):
        runner = AsyncRunner(2)
        controller = _controller(self.tmp, runner, initial=2)
        runner.spawning_greenlet = type("G", (), {"ready": lambda self: False})()
        self.assertEqual(self.poll(controller, 1, virtualUsers=40), "pending")
        self.assertEqual(self.poll(controller), "pending")
        self.assertEqual(self.poll(controller, 2, virtualUsers=10), "pending")
        self.assertEqual(self.users(runner), [40, 10])

    def test_gives_up_loudly_when_the_count_never_matches_and_only_a_new_request_retries(self):
        runner = AsyncRunner(2)
        controller = _controller(self.tmp, runner, initial=2)
        _write_state(self.tmp, 1, virtualUsers=5)
        statuses = [controller.poll_once()["status"] for _ in range(10)]
        self.assertIn("failed", statuses)
        self.assertEqual(self.users(runner), [5] * mlc.MAX_ATTEMPTS)
        outcome = _read_outcome(self.tmp)
        self.assertFalse(outcome["applied"])
        self.assertIn("2", outcome["error"])
        # the same request again: no ramp, and the property change is reported as applied
        self.assertEqual(self.poll(controller, 2, virtualUsers=5, properties={"a": "b"}),
                         "applied")
        self.assertEqual(self.poll(controller, 3, virtualUsers=5, properties={"a": "b"}),
                         "applied")
        self.assertEqual(len(runner.starts), mlc.MAX_ATTEMPTS)
        outcome = _read_outcome(self.tmp)
        self.assertEqual(
            [outcome[k] for k in ("applied", "error", "userCount", "spawnRate", "actions")],
            [True, None, 2, None, []],
        )
        # a different request gets new attempts, even when it wants the same count
        self.assertEqual(self.poll(controller, 4), "pending")
        self.assertEqual(len(runner.starts), mlc.MAX_ATTEMPTS + 1)
        runner.user_count = 5
        self.assertEqual(self.poll(controller), "applied")
        self.assertEqual(_read_outcome(self.tmp)["actions"], ["properties", "start"])

    def test_users_that_leave_after_convergence_are_not_brought_back(self):
        runner = LocalRunner(2)
        controller = _controller(self.tmp, runner, initial=2)
        self.poll(controller, 1, virtualUsers=5)
        runner.user_count = 0  # the script stopped them
        self.assertEqual(self.poll(controller, 2, virtualUsers=5, properties={"a": "b"}),
                         "applied")
        self.assertEqual(len(runner.starts), 1)

    def test_a_master_waits_while_a_worker_is_spawning_or_draining(self):
        runner = MasterRunner(4)
        runner.clients = type("C", (), {"ready": [], "spawning": ["w"], "running": []})()
        controller = _controller(self.tmp, runner, initial=4)
        self.assertEqual(self.poll(controller, 1, virtualUsers=8), "pending")
        self.assertEqual(runner.starts, [])
        runner.clients.spawning, runner.clients.running = [], ["w"]
        self.assertEqual(self.poll(controller), "applied")
        self.assertEqual(self.users(runner), [8])


class MasterDispatchTest(unittest.TestCase):
    def test_no_ramp_while_the_master_is_still_dispatching_one(self):
        # Locust's master shares one generator between ramps: a second start() would crash both.
        with tempfile.TemporaryDirectory() as tmp:
            runner = MasterRunner(4)
            runner._users_dispatcher = type("D", (), {"dispatch_in_progress": True})()
            runner.spawning_completed = False
            controller = _controller(tmp, runner, initial=4)
            _write_state(tmp, 1, virtualUsers=8)
            self.assertEqual(controller.poll_once()["status"], "pending")
            self.assertEqual(runner.starts, [])
            runner.spawning_completed = True
            self.assertEqual(controller.poll_once()["status"], "applied")


class ShapeTest(unittest.TestCase):
    def test_the_verdict_follows_the_content_of_the_revision(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(3)
            runner.environment = type("E", (), {"shape_class": object()})()
            controller = _controller(tmp, runner, initial=3)
            for revision, state, ok in (
                (1, {"virtualUsers": 9}, False),
                (2, {"virtualUsers": 9}, False),  # a retry
                (3, {"virtualUsers": 9, "properties": {"a": "b"}}, False),
                (4, {"paused": True}, False),
                (5, {"properties": {"a": "c"}}, True),
            ):
                _write_state(tmp, revision, **state)
                controller.poll_once()
                outcome = _read_outcome(tmp)
                self.assertEqual((outcome["revision"], outcome["applied"]), (revision, ok))
                self.assertFalse(outcome["paused"])
            self.assertEqual(runner.starts, [])


class ResetStatsTest(unittest.TestCase):
    def test_off_after_the_first_ramp_and_restored_for_the_next_test(self):
        for mode_runner in (LocalRunner, WorkerRunner):
            with tempfile.TemporaryDirectory() as tmp:
                environment = _FakeEnvironment(mode_runner(1))
                environment.reset_stats = True
                environment.events.spawning_complete = _FakeEvent()
                environment.events.test_start = _FakeEvent()
                controller = mlc.start_controller(environment, env={}, directory=tmp)
                controller.stop()
                environment.events.spawning_complete.listeners[0](user_count=1)
                self.assertFalse(environment.reset_stats)
                environment.events.test_start.listeners[0](environment=environment)
                self.assertTrue(environment.reset_stats)


class UnreadableStateTest(unittest.TestCase):
    """The load is never touched on a state we cannot read."""

    def test_missing_file_touches_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            self.assertEqual(controller.poll_once()["status"], "unreadable")
            self.assertEqual(runner.starts, [])
            self.assertEqual(runner.stops, 0)
            self.assertEqual(runner.user_count, 10)

    def test_a_torn_file_keeps_the_last_applied_values_in_force(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, virtualUsers=40)
            controller.poll_once()
            with open(os.path.join(tmp, mlc.RUNTIME_STATE_FILENAME), "w", encoding="utf-8") as fh:
                fh.write('{"revi')
            self.assertEqual(controller.poll_once()["status"], "unreadable")
            self.assertEqual(len(runner.starts), 1)
            self.assertEqual(runner.target_user_count, 40)
            self.assertEqual(runner.stops, 0)

    def test_no_outcome_marker_is_written_for_an_unreadable_state(self):
        # There is no revision to report on, and inventing one would report a
        # revision the greenlet never saw.
        with tempfile.TemporaryDirectory() as tmp:
            controller = _controller(tmp, LocalRunner(10), initial=10)
            controller.poll_once()
            self.assertFalse(os.path.exists(os.path.join(tmp, mlc.OUTCOME_FILENAME)))


class PropertiesTest(unittest.TestCase):
    def test_the_shared_dict_is_updated_in_place(self):
        with tempfile.TemporaryDirectory() as tmp:
            sink = {}
            identity = id(sink)
            controller = _controller(tmp, LocalRunner(10), initial=10, sink=sink)
            _write_state(tmp, 1, properties={"feature.flag.checkout": "v2"})
            controller.poll_once()
            # Same object — a locustfile that did `from maxoperf import properties` at import time
            # must keep seeing live values, which a rebind would silently break.
            self.assertEqual(id(sink), identity)
            self.assertEqual(sink["feature.flag.checkout"], "v2")

    def test_a_removed_key_disappears(self):
        with tempfile.TemporaryDirectory() as tmp:
            sink = {}
            controller = _controller(tmp, LocalRunner(10), initial=10, sink=sink)
            _write_state(tmp, 1, properties={"a": "1", "b": "2"})
            controller.poll_once()
            _write_state(tmp, 2, properties={"a": "1"})
            controller.poll_once()
            self.assertEqual(sink, {"a": "1"})

    def test_non_string_values_are_coerced_rather_than_dropped(self):
        with tempfile.TemporaryDirectory() as tmp:
            sink = {}
            controller = _controller(tmp, LocalRunner(10), initial=10, sink=sink)
            _write_state(tmp, 1, properties={"n": 5})
            controller.poll_once()
            self.assertEqual(sink["n"], "5")


class MasterAndWorkerTest(unittest.TestCase):
    def test_master_mode_drives_the_population(self):
        # This is where the distributed shape matters: MasterRunner.start() is what fans the new
        # user count out to every connected worker.
        with tempfile.TemporaryDirectory() as tmp:
            runner = MasterRunner(10)
            controller = mlc.LocustControlGreenlet(
                runner=runner,
                state_path=os.path.join(tmp, mlc.RUNTIME_STATE_FILENAME),
                outcome_path=os.path.join(tmp, mlc.OUTCOME_FILENAME),
                breadcrumb_dir=tmp,
                initial_user_count=10,
                properties_sink={},
                spawn_seconds=1.0,
            )
            self.assertEqual(controller.mode(), "master")
            _write_state(tmp, 1, virtualUsers=40)
            controller.poll_once()
            self.assertEqual(runner.starts, [(40, 30.0)])
            self.assertEqual(_read_outcome(tmp)["mode"], "master")

    def test_worker_mode_updates_properties_but_never_drives_the_population(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = WorkerRunner(5)
            sink = {}
            controller = mlc.LocustControlGreenlet(
                runner=runner,
                state_path=os.path.join(tmp, mlc.RUNTIME_STATE_FILENAME),
                outcome_path=None,
                breadcrumb_dir=tmp,
                initial_user_count=5,
                properties_sink=sink,
                spawn_seconds=1.0,
            )
            _write_state(tmp, 1, virtualUsers=40, properties={"x": "y"})
            result = controller.poll_once()
            self.assertEqual(result["status"], "applied")
            # The users run HERE, so properties must land …
            self.assertEqual(sink["x"], "y")
            # … but the master owns the spawn plan; a worker start() would fight it.
            self.assertEqual(runner.starts, [])
            self.assertEqual(runner.stops, 0)
            # And a worker must not clobber the master's outcome marker (exactly one is read).
            self.assertFalse(os.path.exists(os.path.join(tmp, mlc.OUTCOME_FILENAME)))


class OutcomeMarkerTest(unittest.TestCase):
    """The outcome reflects what the greenlet did, not that a file was written."""

    def test_success_marker_names_the_revision_and_the_transition(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 9, virtualUsers=40)
            controller.poll_once()
            marker = _read_outcome(tmp)
            self.assertEqual(marker["revision"], 9)
            self.assertTrue(marker["applied"])
            self.assertIsNone(marker["error"])
            self.assertEqual(marker["mechanism"], "locust-runner")
            self.assertEqual(marker["mode"], "local")
            self.assertIn("start", marker["actions"])
            self.assertEqual(marker["userCount"], 40)
            self.assertEqual(marker["spawnRate"], 30.0)
            self.assertFalse(marker["paused"])

    def test_failure_marker_carries_the_engine_error_and_the_revision_is_retried(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            runner.raise_on_start = "runner is quitting"
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 3, virtualUsers=40)
            result = controller.poll_once()
            self.assertEqual(result["status"], "failed")
            marker = _read_outcome(tmp)
            self.assertEqual(marker["revision"], 3)
            self.assertFalse(marker["applied"])
            self.assertIn("runner is quitting", marker["error"])
            # Not advanced: the next tick must retry rather than declare the revision done.
            self.assertEqual(controller.applied_revision(), 0)
            runner.raise_on_start = None
            controller.poll_once()
            self.assertTrue(_read_outcome(tmp)["applied"])
            self.assertEqual(controller.applied_revision(), 3)

    def test_the_marker_is_always_a_complete_json_document(self):
        # Written tmp → fsync → rename, so a concurrent reader sees the previous
        # revision or the new one, never half of either.
        with tempfile.TemporaryDirectory() as tmp:
            controller = _controller(tmp, LocalRunner(10), initial=10)
            for revision in range(1, 12):
                _write_state(tmp, revision, virtualUsers=10 + revision)
                controller.poll_once()
                marker = _read_outcome(tmp)
                self.assertEqual(marker["revision"], revision)
            self.assertEqual(
                [n for n in os.listdir(tmp) if ".tmp-" in n], [], "no temp file left behind"
            )

    def test_a_pause_marker_reports_the_stop(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, paused=True)
            controller.poll_once()
            marker = _read_outcome(tmp)
            self.assertIn("stop", marker["actions"])
            self.assertTrue(marker["paused"])


class NeverRaisesTest(unittest.TestCase):
    """The failure-isolation invariant: nothing here may reach the customer's locustfile."""

    def test_poll_once_survives_a_runner_that_is_not_a_runner(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = LocalRunner(10)
            runner.start = None  # not callable
            controller = _controller(tmp, runner, initial=10)
            _write_state(tmp, 1, virtualUsers=40)
            self.assertEqual(controller.poll_once()["status"], "failed")

    def test_breadcrumb_never_raises_on_an_unwritable_directory(self):
        mlc.breadcrumb("/proc/definitely/not/writable", "stage", "detail")

    def test_start_controller_returns_none_without_a_runner(self):
        self.assertIsNone(mlc.start_controller(object(), env={}, directory="/tmp"))


if __name__ == "__main__":
    unittest.main()
