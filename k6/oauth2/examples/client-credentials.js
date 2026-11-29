// k6 run -e TOKEN_URL=... -e CLIENT_ID=... -e CLIENT_SECRET=... -e API_URL=... client-credentials.js
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

const auth = new OAuth2Client({
  grant: 'client_credentials',
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
  scope: 'api',
});

export const options = { vus: 5, duration: '1m' };

export default function () {
  http.get(__ENV.API_URL, { headers: auth.header() });
}
