// k6 run -e TOKEN_URL=... -e CLIENT_ID=... -e CLIENT_SECRET=... -e REFRESH_TOKEN=... -e API_URL=... refresh-token.js
// Every VU uses the same refresh token: the identity server must not rotate it.
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

const auth = new OAuth2Client({
  grant: 'refresh_token',
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
  refreshToken: __ENV.REFRESH_TOKEN,
});

export default function () {
  http.get(__ENV.API_URL, { headers: auth.header() });
}
