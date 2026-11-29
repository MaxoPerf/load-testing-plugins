import gc

import gevent
import grpc
import pytest
from locust.exception import StopUser

from maxoperf_locust_grpc import GrpcError, _CallDetails, _Interceptor

import echo_pb2

SECRET = "Bearer s3cret-token"


class FakeCall:
    """A call that is finished at once, or later by finish()."""

    def __init__(self, code=grpc.StatusCode.OK, finished=True):
        self._code = code
        self._finished = finished
        self._callbacks = []

    def code(self):
        return self._code

    def cancel(self):
        return False

    def details(self):
        return f"server said {SECRET}"

    def result(self):
        return echo_pb2.EchoReply(message="hello")

    def add_done_callback(self, fn):
        if self._finished:
            fn(self)
        else:
            self._callbacks.append(fn)

    def finish(self):
        for fn in self._callbacks:
            fn(self)


def details(timeout=None, metadata=None):
    return _CallDetails("/testkit.Echo/Unary", timeout, metadata, None, None, None)


def invoke(user, call=None, unary=True, sent=None, **kwargs):
    call = call or FakeCall()

    def continuation(new_details, request):
        if sent is not None:
            sent.append(new_details)
        return call

    return _Interceptor(user)._intercept(unary, continuation, details(**kwargs), None)


@pytest.mark.parametrize(
    "attrs",
    [
        {"host": None},
        {"host": ""},
        {"host": "http://localhost:50051"},
        {"client_cert": "client.pem"},
        {"client_key": "client.key"},
    ],
)
def test_invalid_attributes(make_user, attrs):
    with pytest.raises(ValueError):
        make_user(**attrs)


def test_without_stub_class_only_the_channel_is_offered(make_user):
    user = make_user(stub_class=None)
    assert user.channel and not hasattr(user, "stub")


def test_default_deadline_only_when_the_call_has_none(make_user):
    user, sent = make_user(), []
    invoke(user, sent=sent)
    invoke(user, sent=sent, timeout=5)
    invoke(user, sent=sent, timeout=0)
    assert [d.timeout for d in sent] == [60.0, 5, 0]
    assert sent[0].method == "/testkit.Echo/Unary"
    assert sent[0].metadata is None


def test_default_and_call_metadata_are_merged(make_user):
    user, sent = make_user(metadata=(("authorization", "a"), ("x-team", "t"))), []
    invoke(user, sent=sent, metadata=(("x-id", "1"),))
    invoke(user, sent=sent, metadata=(("authorization", "b"),))
    assert sent[0].metadata == (("authorization", "a"), ("x-team", "t"), ("x-id", "1"))
    assert sent[1].metadata == (("x-team", "t"), ("authorization", "b"))


def test_one_sample_per_call_with_the_status_code_only(make_user, recorder):
    user = make_user(metadata=(("authorization", SECRET),), context=lambda self: {"who": "u1"})
    invoke(user)
    invoke(user, FakeCall(grpc.StatusCode.UNAVAILABLE))
    invoke(user, unary=False)

    ok, failed, stream = recorder.events
    assert ok["request_type"] == "grpc"
    assert ok["name"] == "/testkit.Echo/Unary"
    assert ok["exception"] is None
    assert ok["response_length"] == echo_pb2.EchoReply(message="hello").ByteSize()
    assert ok["context"] == {"who": "u1"}
    assert ok["url"] == "localhost:1" and ok["response"] is None
    assert ok["response_time"] >= 0 and ok["start_time"] > 0
    assert isinstance(failed["exception"], GrpcError)
    assert str(failed["exception"]) == "UNAVAILABLE" and failed["response_length"] == 0
    assert stream["response_length"] == 0
    assert "s3cret" not in repr(recorder.events)


def test_cancelled_not_asked_for_by_the_script_is_skipped_only_while_stopping(make_user, recorder):
    user = make_user()
    cancelled = grpc.StatusCode.CANCELLED
    invoke(user, FakeCall(cancelled))
    assert recorder.failures() == ["CANCELLED"]

    late, ok = FakeCall(cancelled, finished=False), FakeCall(finished=False)
    invoke(user, late, unary=False)
    invoke(user, ok, unary=False)
    user.on_stop()
    late.finish()
    ok.finish()
    assert len(recorder.events) == 2  # the cancelled one is gone, the OK one counts


def test_cancel_kept_after_the_call_is_dropped_returns_false(make_user, recorder):
    cancel = invoke(make_user()).cancel
    gc.collect()
    assert cancel() is False


def test_nothing_is_recorded_after_the_user_greenlet_died(make_user, recorder):
    user = make_user()
    user._greenlet = gevent.spawn(lambda: None)
    user._greenlet.join()
    invoke(user)
    assert recorder.events == []


def stop_on_request(env):
    def listener(**_):
        raise StopUser()

    env.events.request.add_listener(listener)


def test_stop_user_in_the_callers_greenlet_propagates(env, make_user, recorder):
    user = make_user()
    stop_on_request(env)
    with pytest.raises(StopUser):
        invoke(user)
    with pytest.raises(StopUser):
        invoke(user)
    assert len(recorder.events) == 1


def test_stop_user_from_another_greenlet_is_raised_at_the_next_call(env, make_user, recorder):
    user, call, sent = make_user(), FakeCall(finished=False), []
    stop_on_request(env)
    invoke(user, call, unary=False)
    gevent.spawn(call.finish).get()  # must not raise there: gRPC would swallow it
    with pytest.raises(StopUser):
        invoke(user, sent=sent)
    assert sent == [] and len(recorder.events) == 1
