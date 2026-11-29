// k6 run -e TOKEN_URL=... -e CLIENT_ID=... -e CLIENT_SECRET=... -e OAUTH_USERNAME=... -e OAUTH_PASSWORD=... -e API_URL=... password.js
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

const auth = new OAuth2Client({
  grant: 'password',
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET, // leave unset for a public client
  username: __ENV.OAUTH_USERNAME,
  password: __ENV.OAUTH_PASSWORD,
});

export default function () {
  http.get(__ENV.API_URL, { headers: auth.header() });
}
