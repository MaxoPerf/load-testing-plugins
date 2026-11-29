"""Mock identity server. Behaviour: specs/oauth2.md. Fake constant credentials only."""

import base64
import hashlib
import html
import json
import re
import secrets
import threading
import time
from urllib.parse import parse_qsl, unquote_plus, urlencode

CLIENTS = {"mock-client": "mock-secret", "mock-public": None}
DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
REDIRECT = re.compile(r"http://127\.0\.0\.1:\d+/callback|https://example\.test/callback")


def _json(status, obj, headers=()):
    base = [("Content-Type", "application/json"), ("Cache-Control", "no-store")]
    return status, base + list(headers), json.dumps(obj).encode()


def _error(code, status=400, headers=()):
    return _json(status, {"error": code}, headers)


def _password_ok(username, password):
    if username == "alice":
        return password == "wonderland"
    match = re.fullmatch(r"user(\d+)", username or "")
    return bool(match) and password == f"pw{match[1]}"


def _s256(verifier):
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()


class OAuth:
    def __init__(self):
        self.lock = threading.Lock()
        self.stats = {}
        self.access = {}  # token -> (sub, expires_at or None)
        self.refresh = {}  # token -> (client_id, sub, scope)
        self.logins = {}  # request_id -> authorize parameters
        self.codes = {}  # code -> authorize parameters + sub
        self.devices = {}  # device_code -> dict

    def handle(self, method, path, query, headers, body):
        """Return (status, headers, body), or None when the route is unknown."""
        route = {
            ("POST", "/oauth/token"): self.token,
            ("GET", "/oauth/authorize"): self.authorize,
            ("POST", "/oauth/login"): self.login,
            ("POST", "/oauth/device_authorization"): self.device_authorization,
            ("POST", "/oauth/device/approve"): self.device_approve,
            ("GET", "/oauth/protected"): self.protected,
            ("GET", "/oauth/stats"): self.get_stats,
            ("POST", "/oauth/stats/reset"): self.reset_stats,
        }.get((method, path))
        if route is None:
            return None
        form = dict(parse_qsl(query if method == "GET" else body.decode("utf-8", "replace")))
        with self.lock:
            return route(form, headers)

    def _client(self, form, headers):
        """Return the authenticated client id, or None."""
        auth = headers.get("Authorization", "")
        if auth.lower().startswith("basic "):
            try:
                pair = base64.b64decode(auth[6:].strip(), validate=True).decode()
            except ValueError:
                return None
            client_id, _, secret = pair.partition(":")
            client_id, secret = unquote_plus(client_id), unquote_plus(secret)
        else:
            client_id, secret = form.get("client_id", ""), form.get("client_secret")
        if client_id not in CLIENTS:
            return None
        expected = CLIENTS[client_id]
        return client_id if expected is None or secret == expected else None

    def token(self, form, headers):
        grant = form.get("grant_type", "")
        self.stats[grant] = self.stats.get(grant, 0) + 1  # failed requests count too
        client = self._client(form, headers)
        if client is None:
            return _error("invalid_client", 401, [("WWW-Authenticate", "Basic")])
        scope = form.get("scope", "")
        refresh = True
        if grant == "client_credentials":
            if CLIENTS[client] is None:
                return _error("unauthorized_client")
            sub, refresh = client, False
        elif grant == "password":
            sub = form.get("username", "")
            if not _password_ok(sub, form.get("password")):
                return _error("invalid_grant")
        elif grant == "refresh_token":
            known = self.refresh.get(form.get("refresh_token"))
            if known is None or known[0] != client:
                return _error("invalid_grant")
            sub, scope = known[1], scope or known[2]
        elif grant == "authorization_code":
            code = self.codes.pop(form.get("code"), None)  # single use
            if (code is None or code["client_id"] != client
                    or code["redirect_uri"] != form.get("redirect_uri")
                    or _s256(form.get("code_verifier", "")) != code["code_challenge"]):
                return _error("invalid_grant")
            sub, scope = code["sub"], code.get("scope", "")
        elif grant == DEVICE_GRANT:
            device = self.devices.get(form.get("device_code"))
            if device is None or device["client_id"] != client:
                return _error("invalid_grant")
            if time.monotonic() > device["expires_at"]:
                return _error("expired_token")
            scope = device["scope"]
            if not device["approved"] and "fail:" not in scope:
                return _error("authorization_pending")
            sub = "alice"
        else:
            return _error("unsupported_grant_type")

        words = scope.split()
        for word in words:
            if word.startswith("fail:"):
                return _error(word[5:])
        ttl = 3600
        for word in words:
            if word == "ttl:none":
                ttl = None
            elif re.fullmatch(r"ttl:\d+", word):
                ttl = int(word[4:])
        if grant == DEVICE_GRANT:
            del self.devices[form["device_code"]]

        access = "at-" + secrets.token_urlsafe(24)
        self.access[access] = (sub, None if ttl is None else time.monotonic() + ttl)
        reply = {"access_token": access, "token_type": "Bearer"}
        if ttl is not None:
            reply["expires_in"] = ttl
        if refresh:
            reply["refresh_token"] = "rt-" + secrets.token_urlsafe(24)
            self.refresh[reply["refresh_token"]] = (client, sub, scope)
        if scope:
            reply["scope"] = scope
        return _json(200, reply)

    def authorize(self, params, headers):
        if (params.get("client_id") not in CLIENTS
                or not REDIRECT.fullmatch(params.get("redirect_uri", ""))):
            return _error("invalid_request")  # never redirect to an unknown URI
        if (params.get("response_type") != "code" or not params.get("code_challenge")
                or params.get("code_challenge_method") != "S256"):
            return _error("invalid_request")
        request_id = secrets.token_urlsafe(16)
        self.logins[request_id] = params
        page = (
            "<!doctype html><title>Mock login</title>"
            '<form method="post" action="/oauth/login">'
            f'<input type="hidden" name="request_id" value="{html.escape(request_id)}">'
            '<input name="username"><input type="password" name="password">'
            '<button type="submit">Log in</button></form>'
        )
        return 200, [("Content-Type", "text/html; charset=utf-8")], page.encode()

    def login(self, form, headers):
        params = self.logins.get(form.get("request_id"))
        if params is None:
            return _error("invalid_request")
        if not _password_ok(form.get("username"), form.get("password")):
            return _error("access_denied", 401)
        del self.logins[form["request_id"]]
        code = secrets.token_urlsafe(24)
        self.codes[code] = {**params, "sub": form["username"]}
        query = {"code": code}
        if "state" in params:
            query["state"] = params["state"]
        return 302, [("Location", f"{params['redirect_uri']}?{urlencode(query)}")], b""

    def device_authorization(self, form, headers):
        client = self._client(form, headers)
        if client is None:
            return _error("invalid_client", 401)
        device_code = secrets.token_urlsafe(24)
        user_code = secrets.token_hex(4).upper()
        self.devices[device_code] = {
            "client_id": client, "user_code": user_code, "scope": form.get("scope", ""),
            "approved": False, "expires_at": time.monotonic() + 60,
        }
        host = headers.get("Host", "localhost")
        return _json(200, {"device_code": device_code, "user_code": user_code,
                           "verification_uri": f"http://{host}/oauth/device",
                           "interval": 1, "expires_in": 60})

    def device_approve(self, form, headers):
        for device in self.devices.values():
            if device["user_code"] == form.get("user_code"):
                device["approved"] = True
                return _json(200, {"approved": True})
        return _error("invalid_request")

    def protected(self, params, headers):
        scheme, _, token = headers.get("Authorization", "").partition(" ")
        entry = self.access.get(token) if scheme.lower() == "bearer" else None
        if entry is None or (entry[1] is not None and time.monotonic() >= entry[1]):
            return _error("invalid_token", 401, [("WWW-Authenticate", "Bearer")])
        return _json(200, {"sub": entry[0]})

    def get_stats(self, params, headers):
        return _json(200, {"tokenRequests": self.stats})

    def reset_stats(self, form, headers):
        self.stats = {}
        return _json(200, {"tokenRequests": {}})
