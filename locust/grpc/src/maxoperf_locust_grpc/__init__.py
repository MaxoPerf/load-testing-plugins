"""A Locust user for gRPC: call your generated stubs as usual, get one sample per call.

Importing this module makes grpcio cooperate with gevent, so import it before creating
any gRPC channel.
"""

import time
import weakref
from collections import namedtuple
from functools import partialmethod
from pathlib import Path

from locust import User  # first: Locust monkey-patches on import
from locust.exception import StopUser

import gevent
import grpc
import grpc.experimental.gevent

grpc.experimental.gevent.init_gevent()

__all__ = ["GrpcError", "GrpcUser"]
__version__ = "0.1.0"


class GrpcError(Exception):
    """A call that ended with a status other than OK. The message is the status code name only."""


class _CallDetails(
    namedtuple("_CallDetails", "method timeout metadata credentials wait_for_ready compression"),
    grpc.ClientCallDetails,
):
    pass


class _Interceptor(
    grpc.UnaryUnaryClientInterceptor,
    grpc.UnaryStreamClientInterceptor,
    grpc.StreamUnaryClientInterceptor,
    grpc.StreamStreamClientInterceptor,
):
    def __init__(self, user):
        self.user = user

    def _intercept(self, unary_reply, continuation, details, request):
        user = self.user
        if user._stop_user is not None:
            raise user._stop_user

        own = tuple(details.metadata or ())
        replaced = {key for key, _ in own}
        metadata = tuple(kv for kv in user.metadata if kv[0] not in replaced) + own
        details = _CallDetails(
            details.method,
            user.deadline if details.timeout is None else details.timeout,
            metadata or None,
            details.credentials,
            details.wait_for_ready,
            details.compression,
        )

        # Taken now: the done callback may run later, in a gRPC greenlet.
        context = user.context()
        caller = gevent.getcurrent()
        start_time = time.time()
        start = time.perf_counter()

        cancelled = []  # set when the user's script calls cancel()

        def done(call):
            elapsed = (time.perf_counter() - start) * 1000
            code = call.code()
            # Calls interrupted because the user is stopping are not samples.
            if user.greenlet is not None and user.greenlet.dead:
                return
            if (cancelled or user._stopping) and code is grpc.StatusCode.CANCELLED:
                return
            length = 0
            if unary_reply and code is grpc.StatusCode.OK:
                size = getattr(call.result(), "ByteSize", None)
                length = size() if size else 0
            try:
                user.environment.events.request.fire(
                    request_type="grpc",
                    name=details.method,
                    response_time=elapsed,
                    response_length=length,
                    exception=None if code is grpc.StatusCode.OK else GrpcError(code.name),
                    context=context,
                    start_time=start_time,
                    url=user.host,
                    response=None,
                )
            except StopUser as stop:
                # gRPC swallows what a callback raises in its own greenlet, and turns what the
                # interceptor of a stream or future raises into the call's result. Remember it.
                user._stop_user = stop
                if gevent.getcurrent() is caller:
                    raise

        call = continuation(details, request)
        # A weak reference: a call the script drops must still be cancelled by gRPC at once.
        original = weakref.WeakMethod(call.cancel)

        def cancel():
            cancelled.append(True)  # before cancelling: done() may run inside cancel()
            method = original()
            return False if method is None else method()  # None: the call was dropped

        call.cancel = cancel
        call.add_done_callback(done)
        return call

    intercept_unary_unary = intercept_stream_unary = partialmethod(_intercept, True)
    intercept_unary_stream = intercept_stream_stream = partialmethod(_intercept, False)


class GrpcUser(User):
    """Base class for gRPC users. Each user has its own channel (its own connection).

    If you override ``on_stop``, call ``super().on_stop()``: it closes the channel and keeps
    calls cut off by the test stop out of the statistics.
    """

    abstract = True

    stub_class = None
    """Generated ``...Stub`` class; an instance is available as ``self.stub``."""
    ca_cert = None
    client_cert = None
    client_key = None
    secure = False
    """TLS with the system roots. Implied by any certificate path."""
    metadata = ()
    """``(key, value)`` pairs sent with every call; a per-call key replaces the same default key."""
    deadline = 60.0
    """Seconds, used when the call passes no ``timeout``."""
    channel_options = ()

    def __init__(self, environment):
        super().__init__(environment)
        if not self.host or "://" in self.host:
            raise ValueError("GrpcUser needs host = 'host:port' (or --host), without a scheme")
        if bool(self.client_cert) != bool(self.client_key):
            raise ValueError("client_cert and client_key must be given together")
        self._stopping = False
        self._stop_user = None

        options = [("grpc.use_local_subchannel_pool", 1), *self.channel_options]
        if self.secure or self.ca_cert or self.client_cert:
            ca, key, cert = (
                Path(path).read_bytes() if path else None
                for path in (self.ca_cert, self.client_key, self.client_cert)
            )
            channel = grpc.secure_channel(self.host, grpc.ssl_channel_credentials(ca, key, cert), options)
        else:
            channel = grpc.insecure_channel(self.host, options)
        self.channel = grpc.intercept_channel(channel, _Interceptor(self))
        if self.stub_class is not None:
            self.stub = self.stub_class(self.channel)

    def on_stop(self):
        self._stopping = True
        self.channel.close()
