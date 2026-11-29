package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.maxoperf.jmeter.oauth2.functions.AuthUrlFunction;
import com.maxoperf.jmeter.oauth2.functions.ExchangeFunction;
import com.maxoperf.jmeter.oauth2.functions.TokenFunction;
import java.beans.PropertyDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.apache.jmeter.assertions.AssertionResult;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.Function;
import org.apache.jmeter.functions.InvalidVariableException;
import org.apache.jmeter.gui.util.MenuFactory;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.testbeans.gui.TestBeanGUI;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.threads.JMeterContextService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ElementTest {
    @BeforeAll
    static void headless() {
        System.setProperty("java.awt.headless", "true");
        Support.newVariables();
    }

    @BeforeEach
    void thread() {
        Support.newVariables();
    }

    @AfterEach
    void end() {
        new OAuth2TokenConfig().testEnded("host");
    }

    private static OAuth2TokenConfig element(String refName, String tokenUrl) {
        OAuth2TokenConfig element = new OAuth2TokenConfig();
        element.setName("OAuth2 " + refName);
        element.setRefName(refName);
        element.setTokenUrl(tokenUrl);
        element.setClientId("mock-client");
        element.setClientSecret("mock-secret");
        return element;
    }

    private static <T extends Function> T function(T function, String... arguments) throws Exception {
        List<CompoundVariable> parameters = new ArrayList<>();
        for (String argument : arguments) {
            CompoundVariable variable = new CompoundVariable();
            variable.setParameters(argument);
            parameters.add(variable);
        }
        function.setParameters(parameters);
        return function;
    }

    private static String call(Function function) throws Exception {
        return function.execute(null, null);
    }

    private static String failure() {
        AssertionResult result = new OAuth2TokenConfig().getResult(new SampleResult());
        return result.isFailure() ? result.getFailureMessage() : null;
    }

    private static String tokenError(String refName, String... more) throws Exception {
        String[] arguments = new String[more.length + 1];
        arguments[0] = refName;
        System.arraycopy(more, 0, arguments, 1, more.length);
        assertEquals("", call(function(new TokenFunction(), arguments)));
        return failure();
    }

    private static String error(String refName, String status, String code) {
        return "OAuth2 token error [" + refName + "]: status=" + status + " error=" + code;
    }

    @Test
    void guiBuildsTheElement() {
        TestBeanGUI gui = new TestBeanGUI(OAuth2TokenConfig.class);
        assertEquals("OAuth2 Token (MaxoPerf)", gui.getStaticLabel());
        assertTrue(gui.getMenuCategories().contains(MenuFactory.CONFIG_ELEMENTS));
        TestElement element = gui.createTestElement();
        gui.configure(element);
        gui.modifyTestElement(element);
        assertEquals("client_credentials", element.getPropertyAsString("grantType"));
        assertEquals("basic", element.getPropertyAsString("clientAuth"));
        assertEquals("300", element.getPropertyAsString("interactiveTimeoutSeconds"));

        int own = 0;
        for (PropertyDescriptor d : new OAuth2TokenConfigBeanInfo().getPropertyDescriptors()) {
            if (d.getWriteMethod() != null && d.getWriteMethod().getDeclaringClass() == OAuth2TokenConfig.class) {
                own++;
            }
        }
        assertEquals(16, own);
    }

    @Test
    void everyPropertyRoundTrips() throws Exception {
        OAuth2TokenConfig element = new OAuth2TokenConfig();
        for (PropertyDescriptor d : new OAuth2TokenConfigBeanInfo().getPropertyDescriptors()) {
            if (d.getWriteMethod() != null && d.getWriteMethod().getDeclaringClass() == OAuth2TokenConfig.class) {
                d.getWriteMethod().invoke(element, d.getName());
                assertEquals(d.getName(), d.getReadMethod().invoke(element));
            }
        }
        assertFalse(element.expectsModification());
        element.addConfigElement(null);
    }

    @Test
    void serviceLoaderFindsThreeFunctionsAndParameterCountsAreChecked() throws Exception {
        List<String> keys = new ArrayList<>();
        for (Function f : ServiceLoader.load(Function.class)) {
            if (f.getClass().getName().startsWith("com.maxoperf.")) {
                keys.add(f.getReferenceKey());
                assertFalse(f.getArgumentDesc().isEmpty());
                assertTrue(f.getClass().getName().contains(".functions."));
            }
        }
        assertEquals(List.of("__maxoperfOAuth2AuthUrl", "__maxoperfOAuth2Exchange", "__maxoperfOAuth2Token"),
                keys.stream().sorted().collect(Collectors.toList()));
        assertThrows(InvalidVariableException.class, () -> function(new TokenFunction()));
        assertThrows(InvalidVariableException.class, () -> function(new TokenFunction(), "a", "u"));
        assertThrows(InvalidVariableException.class, () -> function(new TokenFunction(), "a", "u", "p", "x"));
        assertThrows(InvalidVariableException.class, () -> function(new AuthUrlFunction(), "a", "b"));
        assertThrows(InvalidVariableException.class, () -> function(new ExchangeFunction(), "a"));
    }

    @Test
    void unknownRefBlankRefDuplicateRefAndBadConfigFailTheSample() throws Exception {
        assertEquals(error("nope", "0", "unknown_ref"), tokenError("nope"));
        assertEquals(error("nope", "0", "unknown_ref"), tokenError("nope"));
        assertEquals(null, failure(), "the flag is cleared once reported");

        element("", "http://x/token").testStarted();
        element("twice", "http://x/token").testStarted();
        element("twice", "http://x/token").testStarted();
        assertEquals(error("twice", "0", "duplicate_ref"), tokenError("twice"));

        OAuth2TokenConfig bad = element("grant", "http://x/token");
        bad.setGrantType("implicit");
        bad.testStarted("host");
        element("url", "").testStarted();
        OAuth2TokenConfig params = element("params", "http://x/token");
        params.setExtraParams("broken");
        params.testStarted();
        OAuth2TokenConfig timeout = element("timeout", "http://x/token");
        timeout.setInteractiveTimeoutSeconds("soon");
        timeout.testStarted();
        OAuth2TokenConfig auth = element("auth", "http://x/token");
        auth.setClientAuth("jwt");
        auth.testStarted();
        for (String grant : new String[] {"refresh_token", "device_code", "authorization_code_scripted",
            "authorization_code_interactive"}) {
            OAuth2TokenConfig missing = element(grant, "http://x/token");
            missing.setGrantType(grant);
            missing.testStarted();
            assertEquals(error(grant, "0", "invalid_config"), tokenError(grant));
        }
        for (String name : new String[] {"grant", "url", "params", "timeout", "auth"}) {
            assertEquals(error(name, "0", "invalid_config"), tokenError(name));
        }

        // an unexpected runtime error at start must not abort the test
        OAuth2Settings broken = Support.settings(null);
        broken.refName = "broken";
        OAuth2Registry.register(broken, null, line -> { });
        assertEquals(error("broken", "0", "internal_error"), tokenError("broken"));
    }

    @Test
    void usernameArgumentsAndScriptedFunctionsNeedTheMatchingGrant() throws Exception {
        element("cc", "http://127.0.0.1:1/token").testStarted();
        assertEquals(error("cc", "0", "invalid_config"), tokenError("cc", "u", "p"));
        assertEquals("", call(function(new AuthUrlFunction(), "cc")));
        assertEquals(error("cc", "0", "invalid_config"), failure());
        assertEquals(error("cc", "connect_error", ""), tokenError("cc"));
        assertEquals(error("cc", "connect_error", ""), tokenError("cc"), "cached failure");

        OAuth2TokenConfig web = element("web", "http://127.0.0.1:1/token");
        web.setGrantType("authorization_code_scripted");
        web.setAuthorizationUrl("http://idp/authorize");
        web.setRedirectUri("https://example.test/callback");
        web.testStarted();
        assertEquals(error("web", "0", "not_logged_in"), tokenError("web"));
        assertEquals("", call(function(new ExchangeFunction(), "web", "https://example.test/callback?state=x")));
        assertEquals(error("web", "0", "state_mismatch"), failure(), "no login pending");

        String url = call(function(new AuthUrlFunction(), "web"));
        assertEquals(url, call(function(new AuthUrlFunction(), "web")), "stable until exchanged");
        String state = Pkce.query(url).get("state");
        assertEquals("", call(function(new ExchangeFunction(), "web", "https://example.test/callback?state=x")));
        assertEquals(error("web", "0", "state_mismatch"), failure());
        assertEquals(url, call(function(new AuthUrlFunction(), "web")), "a wrong state ends nothing");

        String denied = "https://example.test/callback?error=access_denied&state=" + state;
        assertEquals("", call(function(new ExchangeFunction(), "web", denied)));
        assertEquals(error("web", "0", "access_denied"), failure());
        assertEquals(error("web", "0", "access_denied"), tokenError("web"));

        String next = call(function(new AuthUrlFunction(), "web"));
        assertFalse(next.equals(url));
        String redirect = "https://example.test/callback?code=c&state=" + Pkce.query(next).get("state");
        assertEquals("", call(function(new ExchangeFunction(), "web", redirect)));
        assertEquals(error("web", "connect_error", ""), failure());
        assertEquals("", call(function(new ExchangeFunction(), "web", redirect)), "same outcome, no new request");
        assertEquals(error("web", "connect_error", ""), failure());
    }

    /** Two elements with the same client, logged in by two different humans, never share a token. */
    @Test
    void interactiveAndDeviceLoginsAreKeyedPerElement() {
        for (String grant : new String[] {OAuth2Settings.INTERACTIVE, OAuth2Settings.DEVICE}) {
            OAuth2Settings alice = Support.settings("http://x/token");
            alice.grantType = grant;
            alice.refName = "alice";
            OAuth2Settings bob = alice.forUser("", "");
            bob.refName = "bob";
            assertNotEquals(CacheKey.of(alice), CacheKey.of(bob), grant);
            bob.refName = "alice";
            assertEquals(CacheKey.of(alice), CacheKey.of(bob), grant);
            bob.authorizationUrl = "http://other/authorize";
            assertNotEquals(CacheKey.of(alice), CacheKey.of(bob), grant);
        }
        OAuth2Settings one = Support.settings("http://x/token");
        OAuth2Settings two = Support.settings("http://x/token");
        two.refName = "other";
        assertEquals(CacheKey.of(one), CacheKey.of(two), "machine grants still share");
    }

    @Test
    void everyArgumentButThePasswordIsTrimmed() throws Exception {
        List<Map<String, String>> sent = new ArrayList<>();
        try (Support.Stub stub = new Support.Stub(r -> {
            sent.add(Pkce.query(r.body));
            return new String[] {"200", "{\"access_token\":\"at\"}"};
        })) {
            OAuth2TokenConfig password = element("pw", stub.url);
            password.setGrantType("password");
            password.testStarted();
            assertEquals("at", call(function(new TokenFunction(), " pw ", " user ", " pass word ")));
            assertEquals("user", sent.get(0).get("username"));
            assertEquals(" pass word ", sent.get(0).get("password"));

            OAuth2TokenConfig web = element("web", stub.url);
            web.setGrantType("authorization_code_scripted");
            web.setAuthorizationUrl("http://idp/authorize");
            web.setRedirectUri("https://example.test/callback");
            web.testStarted();
            String url = call(function(new AuthUrlFunction(), " web "));
            assertEquals("at", call(function(new ExchangeFunction(), " web ",
                    " https://example.test/callback?code=c&state=" + Pkce.query(url).get("state") + " ")));
        }
    }

    @Test
    void withoutAJMeterThreadNothingBreaks() throws Exception {
        OAuth2TokenConfig web = element("web", "http://127.0.0.1:1/token");
        web.setGrantType("authorization_code_scripted");
        web.setAuthorizationUrl("http://idp/authorize");
        web.setRedirectUri("https://example.test/callback");
        web.testStarted();
        JMeterContextService.getContext().setVariables(null);
        assertEquals("", call(function(new AuthUrlFunction(), "web")));
        assertEquals(null, failure());
    }

    /** Refresh token rotation, omission and invalid_grant, per grant */
    @Test
    void renewalPerGrant() throws Exception {
        AtomicInteger count = new AtomicInteger();
        List<Map<String, String>> sent = new ArrayList<>();
        // lifetime 5 s: every use renews
        try (Support.Stub stub = new Support.Stub(r -> {
            Map<String, String> form = Pkce.query(r.body);
            sent.add(form);
            int n = count.incrementAndGet();
            if ("dead".equals(form.get("refresh_token"))) {
                return new String[] {"400", "{\"error\":\"invalid_grant\"}"};
            }
            String refresh = n == 1 && form.containsKey("username") ? "dead"
                    : n == 2 ? "rotated" : null;
            if ("configured-dead".equals(form.get("refresh_token"))) {
                return new String[] {"400", "{\"error\":\"invalid_grant\"}"};
            }
            return new String[] {"200", "{\"access_token\":\"at" + n + "\",\"expires_in\":5"
                    + (refresh == null ? "" : ",\"refresh_token\":\"" + refresh + "\"") + "}"};
        })) {
            // password: invalid_grant on refresh re-runs the grant
            OAuth2TokenConfig password = element("pw", stub.url);
            password.setGrantType("password");
            password.setUsername("alice");
            password.setPassword("wonderland");
            password.testStarted();
            assertEquals("at1", OAuth2Registry.token("pw", null, null));
            assertEquals("at3", OAuth2Registry.token("pw", null, null));
            assertEquals("dead", sent.get(1).get("refresh_token"));
            assertEquals("password", sent.get(2).get("grant_type"));
            // no refresh token this time: the grant runs again
            assertEquals("at4", OAuth2Registry.token("pw", null, null));
            assertEquals("password", sent.get(3).get("grant_type"));

            // refresh_token grant: rotated tokens are used, omitted ones keep the old one
            count.set(1);
            sent.clear();
            OAuth2TokenConfig refresh = element("rt", stub.url);
            refresh.setGrantType("refresh_token");
            refresh.setRefreshToken("configured");
            refresh.testStarted();
            assertEquals("at2", OAuth2Registry.token("rt", null, null));
            assertEquals("at3", OAuth2Registry.token("rt", null, null));
            assertEquals("at4", OAuth2Registry.token("rt", null, null));
            assertEquals(List.of("configured", "rotated", "rotated"),
                    sent.stream().map(f -> f.get("refresh_token")).collect(Collectors.toList()));

            // refresh_token grant cannot re-run after invalid_grant
            OAuth2TokenConfig dead = element("dead", stub.url);
            dead.setGrantType("refresh_token");
            dead.setRefreshToken("configured-dead");
            dead.testStarted();
            assertThrows(OAuth2Exception.class, () -> OAuth2Registry.token("dead", null, null));
        }
    }

    @Test
    void seededLoginWithoutRefreshTokenCannotRenew() throws Exception {
        OAuth2TokenConfig web = element("web", "http://127.0.0.1:1/token");
        web.testStarted();
        OAuth2Settings s = Support.settings("http://127.0.0.1:1/token");
        s.refName = "device";
        s.grantType = OAuth2Settings.INTERACTIVE;
        s.authorizationUrl = "http://idp/authorize";
        s.redirectUri = "http://example.test/callback";
        OAuth2Registry.register(s, null, line -> { });
        // the login failed at start (non-loopback redirect): permanent
        assertEquals(error("device", "0", "invalid_redirect_uri"), tokenError("device"));
        assertEquals(error("device", "0", "invalid_redirect_uri"), tokenError("device"));

        long now = System.currentTimeMillis();
        TokenCache cache = new TokenCache(() -> now);
        cache.seed(CacheKey.of(s), new Token("old", null, now - 1, now - 1));
        assertEquals("OAuth2 token error [device]: status=0 error=x", assertThrows(OAuth2Exception.class,
                () -> cache.accessToken(CacheKey.of(s), () -> null, old -> {
                    throw new OAuth2Exception("device", 0, "x");
                })).getMessage());
    }
}
