"""Optional HTTP endpoint: ``GET`` / ``PATCH /state`` over ``runtime.json``.

It is only a second *writer* of the file; the controller's reader applies every change.
"""

import hmac
import ipaddress
import json
import logging
import math
import os
import re
import time

from gevent.pywsgi import WSGIServer

from . import (
    HTTP_PORT_ENV_VAR,
    RUNTIME_STATE_FILENAME,
    _highest_revision,
    _note_revision,
    _write_atomic,
    breadcrumb,
)

log = logging.getLogger(__name__)

HOST_ENV_VAR = "MAXOPERF_LIVE_CONTROLS_HTTP_HOST"
TOKEN_ENV_VAR = "MAXOPERF_LIVE_CONTROLS_HTTP_TOKEN"
MARKER_FILENAME = "externally-managed"

MAX_BODY_BYTES = 64 * 1024
MAX_VIRTUAL_USERS = 1_000_000
MAX_PROPERTIES = 100

_ALLOWED_HOST = re.compile(r"(localhost|127\.0\.0\.1|\[::1\])(:[0-9]+)?", re.IGNORECASE)
_STATUS = {
    200: "200 OK",
    400: "400 Bad Request",
    401: "401 Unauthorized",
    403: "403 Forbidden",
    404: "404 Not Found",
    405: "405 Method Not Allowed",
    413: "413 Payload Too Large",
    415: "415 Unsupported Media Type",
    500: "500 Internal Server Error",
}


class BodyError(ValueError):
    """Invalid PATCH body. The message names the field, never the submitted value."""


def _empty_document():
    return {
        "revision": 0,
        "updatedAtUnixMs": None,
        "properties": {},
        "virtualUsers": None,
        "throughputRps": None,
        "paused": False,
        "files": [],
    }


def current_document(directory):
    """The state file's content, normalized, or ``None`` when it is missing or not a JSON object."""
    try:
        with open(os.path.join(directory, RUNTIME_STATE_FILENAME), encoding="utf-8") as fh:
            doc = json.load(fh)
    except (OSError, ValueError, RecursionError):
        return None
    if not isinstance(doc, dict):
        return None
    doc = _normalize(doc)
    _note_revision(doc["revision"])
    return doc


def _is_number(value):
    return type(value) in (int, float)  # excludes bool


def _count(value):
    """``value`` as a non-negative int, or ``None``. ``3.0`` is an integer, ``3.5`` is not."""
    if _is_number(value) and 0 <= value < math.inf and value == int(value):
        return int(value)
    return None


def _normalize(doc):
    """Every schema field present and valid (else its default). Unknown keys are kept."""
    users, rps = _count(doc.get("virtualUsers")), doc.get("throughputRps")
    properties, files = doc.get("properties"), doc.get("files")
    fields = {
        "revision": _count(doc.get("revision")) or 0,
        "updatedAtUnixMs": _count(doc.get("updatedAtUnixMs")),
        "properties": {
            key: value
            for key, value in (properties if isinstance(properties, dict) else {}).items()
            if isinstance(value, str)
        },
        "virtualUsers": users if users is not None and users <= MAX_VIRTUAL_USERS else None,
        "throughputRps": rps if _is_number(rps) and 0 <= rps < math.inf else None,
        "paused": doc.get("paused") is True,
        "files": [f for f in files if isinstance(f, str)] if isinstance(files, list) else [],
    }
    return {**fields, **{key: value for key, value in doc.items() if key not in fields}}


def merge_patch(doc, patch, floor_revision, now_ms):
    """New state document from ``doc`` (or ``None``) plus ``patch``. Raises ``BodyError``."""
    if not isinstance(patch, dict):
        raise BodyError("body must be a JSON object")
    base = _empty_document()
    base.update(doc or {})
    changes = {}
    for key, value in patch.items():
        if key == "virtualUsers":
            if value is not None:
                if not (_is_number(value) and 0 <= value <= MAX_VIRTUAL_USERS and value == int(value)):
                    raise BodyError("virtualUsers must be an integer from 0 to 1000000, or null")
                value = int(value)
        elif key == "throughputRps":
            # NaN fails both comparisons; 1e400 parses to infinity.
            if value is not None and not (_is_number(value) and 0 <= value < math.inf):
                raise BodyError("throughputRps must be a finite number >= 0, or null")
        elif key == "paused":
            if not isinstance(value, bool):
                raise BodyError("paused must be a boolean")
        elif key == "properties":
            value = _merge_properties(base["properties"], value)
        else:
            raise BodyError("unknown key: %s" % key[:64])
        changes[key] = value

    base.update(changes)
    revision = max(int(base["revision"]), int(floor_revision)) + 1
    del base["revision"], base["updatedAtUnixMs"]
    # `revision` first: readers may rely on a cheap head-read.
    return {"revision": revision, "updatedAtUnixMs": now_ms, **base}


def _merge_properties(current, incoming):
    if not isinstance(incoming, dict):
        raise BodyError("properties must be an object")
    merged = dict(current) if isinstance(current, dict) else {}
    for key, value in incoming.items():
        if value is None:
            merged.pop(key, None)
        elif isinstance(value, str):
            merged[key] = value
        else:
            raise BodyError("properties values must be strings or null")
    if len(merged) > MAX_PROPERTIES:
        raise BodyError("properties may hold at most %d keys" % MAX_PROPERTIES)
    return merged


def _patch_state(directory, environ):
    """``(status, body)`` for an authorised ``PATCH /state``."""
    media_type = environ.get("CONTENT_TYPE", "").split(";")[0].strip().lower()
    if media_type != "application/json":
        return 415, {"error": "unsupported_media_type"}
    if int(environ.get("CONTENT_LENGTH") or 0) > MAX_BODY_BYTES:
        return 413, {"error": "payload_too_large"}
    # The whole body is read first (this yields to other greenlets). Everything after it is plain
    # file IO that does not yield, so concurrent PATCHes cannot lose each other's updates.
    raw = environ["wsgi.input"].read(MAX_BODY_BYTES + 1)
    if len(raw) > MAX_BODY_BYTES:
        return 413, {"error": "payload_too_large"}
    try:
        try:
            patch = json.loads(raw.decode("utf-8"))
        except (ValueError, RecursionError):
            raise BodyError("body is not valid JSON") from None
        doc = merge_patch(
            current_document(directory), patch, _highest_revision[0], int(time.time() * 1000)
        )
    except BodyError as exc:
        return 400, {"error": "invalid_body", "detail": str(exc)}
    path = os.path.join(directory, RUNTIME_STATE_FILENAME)
    if not _write_atomic(path, json.dumps(doc) + "\n"):
        log.error("live controls HTTP endpoint could not write %s", path)
        breadcrumb(directory, "http_write_failed", path)
        return 500, {"error": "write_failed"}
    _note_revision(doc["revision"])
    return 200, doc


def make_app(directory, token):
    """WSGI app. Check order: auth or Host, path, method, media type, size, body."""
    expected = ("Bearer " + token).encode("utf-8", "surrogateescape") if token else None

    def handle(environ):
        if expected is not None:
            # WSGI strings are latin-1 decoded bytes. Compare bytes, in constant time.
            sent = environ.get("HTTP_AUTHORIZATION", "").encode("latin-1", "replace")
            if not hmac.compare_digest(sent, expected):
                return 401, {"error": "unauthorized"}
        elif not _ALLOWED_HOST.fullmatch(environ.get("HTTP_HOST", "")):
            return 403, {"error": "forbidden_host"}  # DNS-rebinding guard
        if environ.get("PATH_INFO") != "/state":
            return 404, {"error": "not_found"}
        method = environ.get("REQUEST_METHOD")
        if method == "GET":
            return 200, current_document(directory) or _empty_document()
        if method == "PATCH":
            return _patch_state(directory, environ)
        return 405, {"error": "method_not_allowed"}

    def app(environ, start_response):
        try:
            status, body = handle(environ)
            payload = json.dumps(body).encode("utf-8")
        except Exception as exc:  # never log the request: it carries the token
            log.error("live controls HTTP request failed: %s", type(exc).__name__)
            status, payload = 500, b'{"error": "internal_error"}'
        headers = [("Content-Type", "application/json"), ("Content-Length", str(len(payload)))]
        if status == 401:
            headers.append(("WWW-Authenticate", "Bearer"))
        if status == 405:
            headers.append(("Allow", "GET, PATCH"))
        start_response(_STATUS[status], headers)
        return [payload]

    return app


def _is_loopback(host):
    if host.lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def start_endpoint(directory, env):
    """Start the server when configured and safe. Returns it, or ``None`` (the reason is logged)."""
    raw_port = (env.get(HTTP_PORT_ENV_VAR) or "").strip()
    if not raw_port:
        return None
    if os.path.exists(os.path.join(directory, MARKER_FILENAME)):
        logging.getLogger(__name__).warning(
            "live controls HTTP endpoint not started: the runtime directory is externally managed"
        )
        return None
    if not (raw_port.isascii() and raw_port.isdigit() and 0 < int(raw_port) <= 65535):
        log.error("live controls HTTP endpoint not started: %s is not a port", HTTP_PORT_ENV_VAR)
        return None
    port = int(raw_port)
    host = (env.get(HOST_ENV_VAR) or "").strip() or "127.0.0.1"
    token = (env.get(TOKEN_ENV_VAR) or "").strip() or None
    if token is None and not _is_loopback(host):
        log.error(
            "live controls HTTP endpoint not started: %s is not a loopback address, set %s",
            host,
            TOKEN_ENV_VAR,
        )
        return None
    # No access log and no server error log: both can echo request headers, including the token.
    server = WSGIServer((host, port), make_app(directory, token), log=None, error_log=None)
    try:
        server.start()
    except Exception as exc:
        log.error("live controls HTTP endpoint not started on %s port %d: %s", host, port, exc)
        return None
    log.info("live controls HTTP endpoint listening on %s port %d", host, port)
    return server
