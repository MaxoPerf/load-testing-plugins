// A human logs in once, before the test:
//   node ../bin/login.mjs --authorization-url ... --token-url ... --client-id ... --out maxoperf-oauth2-token.json
//   k6 run -e TOKEN_URL=... -e CLIENT_ID=... -e API_URL=... pkce-interactive.js
// The token file is a secret: do not commit it.
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

// open() resolves relative to this script.
const seed = JSON.parse(open('./maxoperf-oauth2-token.json'));

const auth = new OAuth2Client({
  grant: 'authorization_code',
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
});

export default function () {
  auth.seed(seed); // safe every iteration: a newer token is kept
  http.get(__ENV.API_URL, { headers: auth.header() });
}
