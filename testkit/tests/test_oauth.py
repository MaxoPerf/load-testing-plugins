import base64
import hashlib
import http.client
import json
import re
import time
from urllib.parse import parse_qs, urlencode, urlsplit

import pytest

DEVICE = "urn:ietf:params:oauth:grant-type:device_code"
BASIC = {"Authorization": "Basic " + base64.b64encode(b"mock-client:mock-secret").decode()}
VERIFIER = "v" * 64
CHALLENGE = base64.urlsafe_b64encode(hashlib.sha256(VERIFIER.encode()).digest()).rstrip(b"=").decode()
REDIRECT = "http://127.0.0.1:5555/callback"


@pytest.fixture
def req(http_port):
    def send(method, path, form=None, headers=None):
        conn = http.client.HTTPConnection("localhost", http_port, timeout=5)
        body = urlencode(form) if form is not None else None
        conn.request(method, path, body, headers or {})
        response = conn.getresponse()
        raw = response.read()
        conn.close()
        data = json.loads(raw) if response.headers.get("Content-Type") == "application/json" else raw.decode()
        return response.status, data, response.headers

    return send


def token(req, grant, headers=BASIC, **form):
    status, data, _ = req("POST", "/oauth/token", {"grant_type": grant, **form}, headers)
    return status, data


def sub(req, access):
    status, data, _ = req("GET", "/oauth/protected", headers={"Authorization": f"Bearer {access}"})
    return data["sub"] if status == 200 else status


def test_client_credentials_basic_and_post(req):
    status, data = token(req, "client_credentials")
    assert (status, data["token_type"], data["expires_in"]) == (200, "Bearer", 3600)
    assert "refresh_token" not in data
    assert sub(req, data["access_token"]) == "mock-client"
    status, _ = token(req, "client_credentials", {}, client_id="mock-client", client_secret="mock-secret")
    assert status == 200
    assert token(req, "client_credentials", {}, client_id="mock-client", client_secret="no")[0] == 401
    assert token(req, "client_credentials", {}, client_id="mock-public")[1] == {"error": "unauthorized_client"}


@pytest.mark.parametrize("user,password", [("alice", "wonderland"), ("user42", "pw42")])
def test_password_then_refresh(req, user, password):
    status, data = token(req, "password", username=user, password=password, scope="read ttl:30")
    assert (status, data["expires_in"]) == (200, 30)
    assert sub(req, data["access_token"]) == user
    for _ in range(2):  # the old refresh token stays valid; scope is kept
        status, again = token(req, "refresh_token", refresh_token=data["refresh_token"])
        assert (status, again["expires_in"], sub(req, again["access_token"])) == (200, 30, user)


def test_bad_credentials_and_grants(req):
    assert token(req, "password", username="alice", password="x") == (400, {"error": "invalid_grant"})
    assert token(req, "password", username="user1", password="pw2")[0] == 400
    assert token(req, "refresh_token", refresh_token="nope") == (400, {"error": "invalid_grant"})
    assert token(req, "implicit") == (400, {"error": "unsupported_grant_type"})


def test_fail_and_ttl_scopes(req):
    assert token(req, "client_credentials", scope="a fail:invalid_scope") == (400, {"error": "invalid_scope"})
    status, data = token(req, "client_credentials", scope="ttl:none")
    assert status == 200 and "expires_in" not in data
    short = token(req, "client_credentials", scope="ttl:1")[1]["access_token"]
    assert sub(req, short) == "mock-client"
    time.sleep(1.1)
    assert sub(req, short) == 401
    assert sub(req, "unknown") == 401


def authorize(req, client="mock-public", redirect=REDIRECT, **extra):
    params = {"response_type": "code", "client_id": client, "redirect_uri": redirect, "state": "s1",
              "code_challenge": CHALLENGE, "code_challenge_method": "S256", **extra}
    return req("GET", "/oauth/authorize?" + urlencode(params))


def login(req, page, user="alice", password="wonderland"):
    assert 'action="/oauth/login"' in page
    request_id = re.search(r'name="request_id" value="([^"]+)"', page)[1]
    return req("POST", "/oauth/login", {"request_id": request_id, "username": user, "password": password})


def code_of(req, **authorize_args):
    status, _, headers = login(req, authorize(req, **authorize_args)[1])
    assert status == 302
    location = urlsplit(headers["Location"])
    query = parse_qs(location.query)
    assert query["state"] == ["s1"]
    return query["code"][0]


@pytest.mark.parametrize("redirect", [REDIRECT, "https://example.test/callback"])
def test_authorization_code_pkce(req, redirect):
    code = code_of(req, redirect=redirect, scope="ttl:20")
    form = {"client_id": "mock-public", "code": code, "redirect_uri": redirect, "code_verifier": VERIFIER}
    status, data = token(req, "authorization_code", {}, **form)
    assert (status, data["expires_in"], sub(req, data["access_token"])) == (200, 20, "alice")
    assert token(req, "authorization_code", {}, **form)[0] == 400  # single use
    refreshed = token(req, "refresh_token", {}, client_id="mock-public", refresh_token=data["refresh_token"])
    assert refreshed[0] == 200


def test_pkce_mismatch(req):
    form = {"client_id": "mock-public", "code": code_of(req), "redirect_uri": REDIRECT,
            "code_verifier": "w" * 64}
    assert token(req, "authorization_code", {}, **form) == (400, {"error": "invalid_grant"})


def test_authorize_rejects_bad_requests(req):
    assert authorize(req, redirect="https://evil.test/callback")[0] == 400
    assert authorize(req, redirect="http://127.0.0.1:1/other")[0] == 400
    assert authorize(req, client="nobody")[0] == 400
    assert authorize(req, code_challenge_method="plain")[0] == 400
    page = authorize(req)[1]
    assert login(req, page, password="bad")[0] == 401
    assert login(req, page)[0] == 302  # the form can be retried


def test_device_pending_then_approved(req):
    status, device, _ = req("POST", "/oauth/device_authorization", {"client_id": "mock-public"})
    assert (status, device["interval"], device["expires_in"]) == (200, 1, 60)
    assert device["verification_uri"].startswith("http://localhost:")
    form = {"client_id": "mock-public", "device_code": device["device_code"]}
    assert token(req, DEVICE, {}, **form) == (400, {"error": "authorization_pending"})
    assert req("POST", "/oauth/device/approve", {"user_code": "WRONG"})[0] == 400
    assert req("POST", "/oauth/device/approve", {"user_code": device["user_code"]})[0] == 200
    status, data = token(req, DEVICE, {}, **form)
    assert (status, sub(req, data["access_token"])) == (200, "alice")
    assert token(req, DEVICE, {}, **form)[1] == {"error": "invalid_grant"}


def test_device_fail_scope(req):
    device = req("POST", "/oauth/device_authorization",
                 {"client_id": "mock-public", "scope": "fail:slow_down"})[1]
    form = {"client_id": "mock-public", "device_code": device["device_code"]}
    assert token(req, DEVICE, {}, **form) == (400, {"error": "slow_down"})


def test_stats_count_failed_requests_and_reset(req):
    req("POST", "/oauth/stats/reset")
    token(req, "client_credentials")
    token(req, "client_credentials", {})  # no client authentication
    token(req, "client_credentials", scope="fail:x")
    token(req, "password", username="alice", password="bad")
    assert req("GET", "/oauth/stats")[1] == {"tokenRequests": {"client_credentials": 3, "password": 1}}
    req("POST", "/oauth/stats/reset")
    assert req("GET", "/oauth/stats")[1] == {"tokenRequests": {}}


def test_unknown_route(req):
    assert req("GET", "/oauth/nothing")[0] == 404
