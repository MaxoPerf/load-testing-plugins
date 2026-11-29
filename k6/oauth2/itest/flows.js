// Every flow in a real k6 process against the testkit mock identity server. One VU, run by ../test.sh.
import { check, group, sleep } from 'k6';
import http from 'k6/http';
import { Counter } from 'k6/metrics';

import { OAuth2Client, OAuth2Error } from '../index.js';

const IDP = __ENV.TESTKIT_URL || 'http://localhost:8080';
const flowsDone = new Counter('flows_done');

export const options = {
  vus: 1,
  iterations: 1,
  setupTimeout: '1m',
  // The library must still read token responses.
  discardResponseBodies: true,
  // An exception does not fail a k6 run; the counter does.
  thresholds: { checks: ['rate==1'], flows_done: ['count==1'] },
};

const confidential = { tokenUrl: `${IDP}/oauth/token`, clientId: 'mock-client', clientSecret: 'mock-secret' };
const posting = { ...confidential, clientAuth: 'post' };
const open_ = { tokenUrl: `${IDP}/oauth/token`, clientId: 'mock-public' };
const clients = { basic: confidential, post: posting, public: open_ };
const text = { responseType: 'text' };

const deviceClient = new OAuth2Client({
  ...confidential,
  grant: 'device_code',
  deviceAuthorizationUrl: `${IDP}/oauth/device_authorization`,
});

export function setup() {
  return deviceClient.deviceLogin({
    onPrompt: ({ userCode }) => {
      // Approve only after a pending poll has happened.
      sleep(0.1);
      http.post(`${IDP}/oauth/device/approve`, { user_code: userCode });
    },
  });
}

function subject(headers) {
  const response = http.get(`${IDP}/oauth/protected`, { headers, ...text });
  return response.status === 200 ? response.json('sub') : `status ${response.status}`;
}
const resetStats = () => http.post(`${IDP}/oauth/stats/reset`);
const requests = (grant) => http.get(`${IDP}/oauth/stats`, text).json('tokenRequests')[grant] || 0;
const is = (name, actual, expected) => check(actual, { [name]: (value) => value === expected });

function failure(fn) {
  try {
    fn();
  } catch (error) {
    return error;
  }
  return {};
}

function scriptedLogin(client, user, password) {
  const request = client.authorizationRequest();
  const page = http.get(request.url, text);
  const requestId = page.html().find('input[name=request_id]').attr('value');
  const response = http.post(
    `${IDP}/oauth/login`,
    { request_id: requestId, username: user, password },
    { redirects: 0 },
  );
  return client.exchangeRedirect(request, response.headers.Location);
}

export default function (deviceToken) {
  group('basic grants', () => {
    for (const [name, config] of Object.entries(clients)) {
      if (name !== 'public') {
        const auth = new OAuth2Client({ ...config, grant: 'client_credentials', scope: 'api' });
        is(`client_credentials ${name}`, subject(auth.header()), 'mock-client');
      }
      const password = new OAuth2Client({ ...config, grant: 'password', username: 'alice', password: 'wonderland' });
      is(`password ${name}`, subject(password.header()), 'alice');

      const refresh = new OAuth2Client({ ...config, grant: 'refresh_token', refreshToken: password.token().refreshToken });
      is(`refresh_token ${name}`, subject(refresh.header()), 'alice');
    }
  });

  group('caching and refresh', () => {
    resetStats();
    const auth = new OAuth2Client({ ...confidential, grant: 'client_credentials', scope: 'ttl:12' });
    for (let i = 0; i < 5; i++) auth.header();
    is('5 calls make 1 token request', requests('client_credentials'), 1);
    const user = new OAuth2Client({ ...confidential, grant: 'password', scope: 'ttl:12', username: 'alice', password: 'wonderland' });
    const first = user.token().accessToken;
    sleep(3);
    auth.header();
    is('exactly one more after the refresh point', requests('client_credentials'), 2);
    check(user.token().accessToken, { 'refresh gives a new token': (t) => t !== first });
    is('refresh token used', requests('refresh_token'), 1);
    is('password grant not repeated', requests('password'), 1);
    is('refreshed token works', subject(user.header()), 'alice');
  });

  group('negative cache', () => {
    resetStats();
    const auth = new OAuth2Client({ ...confidential, grant: 'client_credentials', scope: 'fail:invalid_client' });
    for (let i = 0; i < 3; i++) {
      const error = failure(() => auth.token());
      check(error, {
        'typed error': (e) => e instanceof OAuth2Error,
        'status and error': (e) => e.status === 400 && e.error === 'invalid_client',
        message: (e) => e.message === 'oauth2 request failed: status=400 error=invalid_client',
      });
      console.log(error.message);
    }
    is('3 calls, 1 token request', requests('client_credentials'), 1);
    const down = new OAuth2Client({ ...confidential, tokenUrl: 'http://127.0.0.1:1/token', grant: 'client_credentials' });
    is('connection refused', failure(() => down.token()).status, 0);
  });

  group('refresh token key separation', () => {
    const tokenOf = (user, password) =>
      new OAuth2Client({ ...confidential, grant: 'password', username: user, password }).token().refreshToken;
    const first = tokenOf('user3', 'pw3');
    const second = tokenOf('user2', 'pw2');
    resetStats();
    const a = new OAuth2Client({ ...confidential, grant: 'refresh_token', refreshToken: first });
    const b = new OAuth2Client({ ...confidential, grant: 'refresh_token', refreshToken: second });
    is('first user', subject(a.header()), 'user3');
    is('second user', subject(b.header()), 'user2');
    is('one request each', requests('refresh_token'), 2);
  });

  group('scripted PKCE', () => {
    for (const [name, config] of Object.entries(clients)) {
      const auth = new OAuth2Client({
        ...config,
        grant: 'authorization_code',
        scope: `api ${name}`,
        authorizationUrl: `${IDP}/oauth/authorize`,
        redirectUri: 'https://example.test/callback',
      });
      is(`login required ${name}`, failure(() => auth.token()).error, 'login_required');
      scriptedLogin(auth, `user${__VU}`, `pw${__VU}`);
      is(`pkce ${name}`, subject(auth.header()), `user${__VU}`);
      const request = auth.authorizationRequest();
      is(
        `state mismatch ${name}`,
        failure(() => auth.exchangeRedirect(request, 'https://example.test/callback?state=x&code=y')).error,
        'state_mismatch',
      );
    }
  });

  group('device', () => {
    deviceClient.seed(deviceToken);
    is('device token from setup()', subject(deviceClient.header()), 'alice');
  });

  flowsDone.add(1);
}
