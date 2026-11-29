package com.maxoperf.jmeter.oauth2;

import com.maxoperf.jmeter.oauth2.functions.OAuth2Function;
import org.apache.jmeter.assertions.Assertion;
import org.apache.jmeter.assertions.AssertionResult;
import org.apache.jmeter.config.ConfigElement;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.testbeans.TestBean;
import org.apache.jmeter.testelement.AbstractTestElement;
import org.apache.jmeter.testelement.TestStateListener;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;

/**
 * "OAuth2 Token (MaxoPerf)": registers a named configuration at test start and, as an assertion,
 * fails the sample whose token could not be obtained. Deliberately not a ConfigTestElement, which
 * JMeter would merge (client id, username, ...) into samplers.
 */
public class OAuth2TokenConfig extends AbstractTestElement
        implements TestBean, ConfigElement, TestStateListener, Assertion {
    private static final long serialVersionUID = 1L;

    private String refName;
    private String grantType;
    private String tokenUrl;
    private String authorizationUrl;
    private String deviceAuthorizationUrl;
    private String clientId;
    private String clientSecret;
    private String clientAuth;
    private String scope;
    private String audience;
    private String username;
    private String password;
    private String refreshToken;
    private String redirectUri;
    private String extraParams;
    private String interactiveTimeoutSeconds;

    @Override
    public void testStarted() {
        OAuth2Settings s = new OAuth2Settings();
        s.refName = trim(refName, "");
        s.grantType = trim(grantType, OAuth2Settings.CLIENT_CREDENTIALS);
        s.tokenUrl = trim(tokenUrl, "");
        s.authorizationUrl = trim(authorizationUrl, "");
        s.deviceAuthorizationUrl = trim(deviceAuthorizationUrl, "");
        s.clientId = trim(clientId, "");
        s.clientSecret = value(clientSecret);
        s.clientAuth = trim(clientAuth, "basic");
        s.scope = trim(scope, "");
        s.audience = trim(audience, "");
        s.username = value(username);
        s.password = value(password);
        s.refreshToken = trim(refreshToken, "");
        s.redirectUri = trim(redirectUri, "");
        OAuth2Exception invalid = null;
        try {
            s.extraParams = OAuth2Settings.parseParams(s.refName, value(extraParams));
            s.interactiveTimeoutSeconds = Integer.parseInt(trim(interactiveTimeoutSeconds, "300"));
        } catch (OAuth2Exception e) {
            invalid = e;
        } catch (NumberFormatException e) {
            invalid = new OAuth2Exception(s.refName, 0, "invalid_config");
        }
        OAuth2Registry.register(s, invalid, line -> {
            System.out.println(line);
            org.slf4j.LoggerFactory.getLogger(OAuth2TokenConfig.class).info(line);
        });
    }

    @Override
    public void testStarted(String host) {
        testStarted();
    }

    @Override
    public void testEnded() {
        OAuth2Registry.clear();
    }

    @Override
    public void testEnded(String host) {
        testEnded();
    }

    /** Runs on per-thread clones, which have no bean fields: only the thread's flag is read. */
    @Override
    public AssertionResult getResult(SampleResult response) {
        AssertionResult result = new AssertionResult(getName());
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        Object failure = variables == null ? null : variables.remove(OAuth2Function.FAILURE_VARIABLE);
        if (failure != null) {
            result.setFailure(true);
            result.setFailureMessage(failure.toString());
        }
        return result;
    }

    @Override
    public void addConfigElement(ConfigElement config) {
        // nothing is merged into this element
    }

    @Override
    public boolean expectsModification() {
        return false;
    }

    private static String value(String text) {
        return text == null ? "" : text;
    }

    private static String trim(String text, String fallback) {
        return value(text).trim().isEmpty() ? fallback : text.trim();
    }

    public String getRefName() {
        return refName;
    }

    public void setRefName(String refName) {
        this.refName = refName;
    }

    public String getGrantType() {
        return grantType;
    }

    public void setGrantType(String grantType) {
        this.grantType = grantType;
    }

    public String getTokenUrl() {
        return tokenUrl;
    }

    public void setTokenUrl(String tokenUrl) {
        this.tokenUrl = tokenUrl;
    }

    public String getAuthorizationUrl() {
        return authorizationUrl;
    }

    public void setAuthorizationUrl(String authorizationUrl) {
        this.authorizationUrl = authorizationUrl;
    }

    public String getDeviceAuthorizationUrl() {
        return deviceAuthorizationUrl;
    }

    public void setDeviceAuthorizationUrl(String deviceAuthorizationUrl) {
        this.deviceAuthorizationUrl = deviceAuthorizationUrl;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getClientSecret() {
        return clientSecret;
    }

    public void setClientSecret(String clientSecret) {
        this.clientSecret = clientSecret;
    }

    public String getClientAuth() {
        return clientAuth;
    }

    public void setClientAuth(String clientAuth) {
        this.clientAuth = clientAuth;
    }

    public String getScope() {
        return scope;
    }

    public void setScope(String scope) {
        this.scope = scope;
    }

    public String getAudience() {
        return audience;
    }

    public void setAudience(String audience) {
        this.audience = audience;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getRefreshToken() {
        return refreshToken;
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken = refreshToken;
    }

    public String getRedirectUri() {
        return redirectUri;
    }

    public void setRedirectUri(String redirectUri) {
        this.redirectUri = redirectUri;
    }

    public String getExtraParams() {
        return extraParams;
    }

    public void setExtraParams(String extraParams) {
        this.extraParams = extraParams;
    }

    public String getInteractiveTimeoutSeconds() {
        return interactiveTimeoutSeconds;
    }

    public void setInteractiveTimeoutSeconds(String interactiveTimeoutSeconds) {
        this.interactiveTimeoutSeconds = interactiveTimeoutSeconds;
    }
}
