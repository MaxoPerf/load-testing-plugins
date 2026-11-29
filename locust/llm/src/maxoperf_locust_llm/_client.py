"""HTTP, total deadline and Locust events around StreamParser."""

import json
import os
import time

import gevent
import requests
import urllib3

from ._parser import StreamParser

_PATHS = {"openai": "/chat/completions", "anthropic": "/v1/messages"}
_TIMEOUTS = (requests.Timeout, urllib3.exceptions.TimeoutError, TimeoutError)
_DRAIN_S = 1


class LLMError(Exception):
    """A failed call. The text is only the code, so Locust's failure table stays small."""

    def __repr__(self):
        return str(self)


class LLMClient:
    """Streaming chat client for use inside any Locust user.

    provider is "openai" (base URL includes /v1) or "anthropic" (without /v1).
    base_url defaults to user.host.
    """

    def __init__(self, user, *, provider, api_key, base_url=None, include_usage=True,
                 timeout=120.0, ttft_row=None, headers=None):
        if provider not in _PATHS:
            raise ValueError("provider must be 'openai' or 'anthropic'")
        base_url = base_url or user.host
        if not base_url or not base_url.lower().startswith(("http://", "https://")):
            raise ValueError("base_url (or the user's host) must be an http(s) URL")
        if not isinstance(api_key, str):
            raise ValueError("api_key must be a string")
        if not timeout or timeout <= 0:
            raise ValueError("timeout must be a positive number of seconds")
        self._user = user
        self._provider = provider
        self._url = base_url.rstrip("/") + _PATHS[provider]
        self._include_usage = include_usage
        self._timeout = timeout
        self._ttft_row = os.environ.get("MAXOPERF_LLM_TTFT_ROW") == "1" if ttft_row is None else ttft_row
        key = api_key.strip()
        auth = (
            {"Authorization": f"Bearer {key}"}
            if provider == "openai"
            else {"x-api-key": key, "anthropic-version": "2023-06-01"}
        )
        self._headers = {
            **auth,
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "Accept-Encoding": "identity",
            **(headers or {}),
        }
        self._session = requests.Session()
        self._session.auth = lambda request: request  # keeps ~/.netrc from replacing the key

    def chat(self, model, messages, *, name=None, extra=None):
        """Send one streaming request and record one "LLM" sample. Request failures do not raise."""
        parser = StreamParser(self._provider)
        wall = time.time()
        try:
            request = self._prepare(model, messages, extra)
        except Exception:  # never let the cause out: requests puts header values in its messages
            request = None
        start = time.perf_counter()
        if request is None:
            end, status, error, received = start, None, "config_error", 0
        else:
            end, status, error, received = self._stream(request, parser, start)
        result = parser.result(start, end, status_code=status, error_code=error,
                               bytes_received=received)
        self._report(name or str(model), result, wall)
        return result

    def _prepare(self, model, messages, extra):
        body = {**(extra or {}), "model": model, "messages": messages, "stream": True}
        if self._provider == "anthropic":
            body.setdefault("max_tokens", 1024)
        elif self._include_usage:
            body["stream_options"] = {**(body.get("stream_options") or {}), "include_usage": True}
        for value in self._headers.values():
            value.encode("latin-1")  # otherwise it only fails while sending
        data = json.dumps(body, allow_nan=False).encode()
        return self._session.prepare_request(
            requests.Request("POST", self._url, headers=self._headers, data=data)
        )

    def _stream(self, request, parser, start):
        """Returns (end time, status, error code, bytes received).

        GreenletExit (the user is being stopped) and foreign gevent timeouts propagate.
        """
        status = error = response = end = None
        received = 0
        deadline = gevent.Timeout(self._timeout)
        deadline.start()
        try:
            settings = self._session.merge_environment_settings(request.url, {}, True, None, None)
            response = self._session.send(
                request, timeout=self._timeout, allow_redirects=False, **settings
            )
            status = response.status_code
            if not 200 <= status < 300:
                error = f"http_{status}"
            else:
                # read1 hands over bytes as they arrive; iter_content/iter_lines can hold them back.
                while not (parser.done or parser.error_code):
                    data = response.raw.read1(65536, decode_content=True)
                    if not data:
                        error = "stream_truncated"
                        break
                    received += len(data)
                    end = time.perf_counter()
                    parser.feed(data, end)
                error = parser.error_code or error
            deadline.close()
            if parser.done:
                self._drain(response)
        except gevent.Timeout as expired:
            if expired is not deadline:
                raise
            error = "timeout"
        except _TIMEOUTS:
            error = "timeout"
        except Exception:  # mapped to a code on purpose: the text may contain the key
            error = "connect_error" if status is None else "stream_truncated"
        finally:
            deadline.close()
            if response is not None:
                response.close()
        # a failed call lasts until the failure, not until the last chunk
        if error or end is None:
            end = time.perf_counter()
        return end, status, error, received

    @staticmethod
    def _drain(response):
        """Read what follows the end marker so the connection goes back to the pool."""
        with gevent.Timeout(_DRAIN_S, False):
            try:
                while response.raw.read1(65536, decode_content=True):
                    pass
            except Exception:
                pass  # the result is already complete; close() then drops the connection

    def _report(self, name, result, wall):
        def fire(name, response_time, length, exception):
            # Outside any try/except: a listener may raise StopUser and it must get through.
            self._user.environment.events.request.fire(
                request_type="LLM",
                name=name,
                response_time=response_time,
                response_length=length,
                exception=exception,
                context=self._user.context(),
                start_time=wall,
                url=self._url,
                response=None,
            )

        try:
            error = LLMError(result.error_code) if result.error_code else None
            fire(name, result.duration_ms, result.bytes_received, error)
        finally:
            if self._ttft_row and result.ok and result.ttft_ms is not None:
                fire(f"{name} [ttft]", result.ttft_ms, 0, None)
