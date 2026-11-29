package com.maxoperf.jmeter.oauth2;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The element's values, read once at test start. Blank values are empty strings. */
final class OAuth2Settings {
    static final String CLIENT_CREDENTIALS = "client_credentials";
    static final String PASSWORD = "password";
    static final String REFRESH_TOKEN = "refresh_token";
    static final String SCRIPTED = "authorization_code_scripted";
    static final String INTERACTIVE = "authorization_code_interactive";
    static final String DEVICE = "device_code";
    static final List<String> GRANTS =
            Arrays.asList(CLIENT_CREDENTIALS, PASSWORD, REFRESH_TOKEN, SCRIPTED, INTERACTIVE, DEVICE);
    static final String DEFAULT_REDIRECT = "http://127.0.0.1:0/callback";

    String refName = "";
    String grantType = CLIENT_CREDENTIALS;
    String tokenUrl = "";
    String authorizationUrl = "";
    String deviceAuthorizationUrl = "";
    String clientId = "";
    String clientSecret = "";
    String clientAuth = "basic";
    String scope = "";
    String audience = "";
    String username = "";
    String password = "";
    String refreshToken = "";
    String redirectUri = "";
    Map<String, String> extraParams = new LinkedHashMap<>();
    int interactiveTimeoutSeconds = 300;

    /** A copy for one virtual user's password grant. */
    OAuth2Settings forUser(String user, String secret) {
        OAuth2Settings copy = new OAuth2Settings();
        copy.refName = refName;
        copy.grantType = grantType;
        copy.tokenUrl = tokenUrl;
        copy.clientId = clientId;
        copy.clientSecret = clientSecret;
        copy.clientAuth = clientAuth;
        copy.scope = scope;
        copy.audience = audience;
        copy.username = user;
        copy.password = secret;
        copy.extraParams = extraParams;
        return copy;
    }

    /** One {@code key=value} per line. */
    static Map<String, String> parseParams(String refName, String lines) throws OAuth2Exception {
        Map<String, String> params = new LinkedHashMap<>();
        for (String line : lines.split("\\R")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals < 1) {
                throw new OAuth2Exception(refName, 0, "invalid_config");
            }
            params.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
        }
        return params;
    }

    void validate() throws OAuth2Exception {
        boolean valid = GRANTS.contains(grantType)
                && !tokenUrl.isEmpty()
                && (clientAuth.equals("basic") || clientAuth.equals("post"))
                && (!(grantType.equals(SCRIPTED) || grantType.equals(INTERACTIVE)) || !authorizationUrl.isEmpty())
                && (!grantType.equals(SCRIPTED) || !redirectUri.isEmpty())
                && (!grantType.equals(DEVICE) || !deviceAuthorizationUrl.isEmpty())
                && (!grantType.equals(REFRESH_TOKEN) || !refreshToken.isEmpty());
        if (!valid) {
            throw new OAuth2Exception(refName, 0, "invalid_config");
        }
    }
}
