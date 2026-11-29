// Device code flow: the verification URL and code are printed at test start, then k6 waits for approval.
// k6 run -e DEVICE_AUTHORIZATION_URL=... -e TOKEN_URL=... -e CLIENT_ID=... -e API_URL=... device.js
import http from 'k6/http';
import { OAuth2Client } from '../index.js';

const auth = new OAuth2Client({
  grant: 'device_code',
  deviceAuthorizationUrl: __ENV.DEVICE_AUTHORIZATION_URL,
  tokenUrl: __ENV.TOKEN_URL,
  clientId: __ENV.CLIENT_ID,
  clientSecret: __ENV.CLIENT_SECRET,
});

// The default of 60 s is too short for a human.
export const options = { setupTimeout: '10m' };

export function setup() {
  return auth.deviceLogin();
}

export default function (token) {
  auth.seed(token);
  http.get(__ENV.API_URL, { headers: auth.header() });
}
