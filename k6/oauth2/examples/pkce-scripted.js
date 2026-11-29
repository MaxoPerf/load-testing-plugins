// Authorization code + PKCE, one login per VU. Adapt the two login requests to your identity server.
// k6 run -e IDP=... -e AUTHORIZATION_URL=... -e TOKEN_URL=... -e CLIENT_ID=... -e REDIRECT_URI=... -e API_URL=... pkce-scripted.js
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

const auth = new OAuth2Client({
  grant: 'authorization_code',
  authorizationUrl: __ENV.AUTHORIZATION_URL,
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
  redirectUri: __ENV.REDIRECT_URI,
});

let loggedIn = false;

function login() {
  const request = auth.authorizationRequest();
  const page = http.get(request.url, { tags: { name: 'authorize' } });
  const requestId = page.html().find('input[name=request_id]').attr('value');
  const response = http.post(
    `${__ENV.IDP}/oauth/login`,
    { request_id: requestId, username: `user${__VU}`, password: `pw${__VU}` },
    { redirects: 0 }, // keep the redirect (and its code) instead of following it
  );
  auth.exchangeRedirect(request, response.headers.Location);
  loggedIn = true;
}

export default function () {
  if (!loggedIn) login();
  http.get(__ENV.API_URL, { headers: auth.header() });
}
