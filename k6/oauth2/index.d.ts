export type Grant =
  | 'client_credentials'
  | 'password'
  | 'refresh_token'
  | 'authorization_code'
  | 'device_code';

export interface OAuth2Config {
  grant: Grant;
  tokenUrl: string;
  clientId: string;
  /** Omit for a public client. */
  clientSecret?: string;
  /** Default 'basic'. */
  clientAuth?: 'basic' | 'post';
  authorizationUrl?: string;
  deviceAuthorizationUrl?: string;
  redirectUri?: string;
  scope?: string;
  audience?: string;
  username?: string;
  password?: string;
  refreshToken?: string;
  /** Added to authorization, device and token requests. */
  extraParams?: Record<string, string>;
}

export interface Token {
  accessToken: string;
  tokenType: string;
  refreshToken?: string;
  /** Epoch milliseconds. */
  expiresAtMs?: number;
  /** Epoch milliseconds. */
  refreshAtMs?: number;
  scope?: string;
  idToken?: string;
}

export interface AuthorizationRequest {
  url: string;
  state: string;
  codeVerifier: string;
}

export interface DevicePrompt {
  verificationUri: string;
  verificationUriComplete?: string;
  userCode: string;
  expiresIn: number;
}

export class OAuth2Error extends Error {
  /** HTTP status, or 0 when there was no response. */
  status: number;
  error: string;
  constructor(status: number, error: string);
}

export class OAuth2Client {
  constructor(config: OAuth2Config);
  token(): Token;
  header(): { Authorization: string };
  seed(token: Token): void;
  authorizationRequest(): AuthorizationRequest;
  exchangeRedirect(request: AuthorizationRequest, redirectUrl: string): Token;
  deviceLogin(options?: { onPrompt?: (prompt: DevicePrompt) => void }): Token;
}
