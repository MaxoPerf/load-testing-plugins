package com.maxoperf.jmeter.oauth2;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The configurations of the running test, by {@code refName}, and the token cache of this JVM. */
public final class OAuth2Registry {
    private static final Logger LOG = LoggerFactory.getLogger(OAuth2Registry.class);
    private static final String SCRIPTED_VARIABLE = "maxoperf.oauth2.scripted.";
    static final TokenCache CACHE = new TokenCache(System::currentTimeMillis);
    static final TokenClient CLIENT = new TokenClient(30_000);
    private static final Map<String, Registration> REGISTRATIONS = new ConcurrentHashMap<>();
    private static final Map<String, OAuth2Exception> UNKNOWN = new ConcurrentHashMap<>();

    private static final class Registration {
        final OAuth2Settings settings;
        /** Set when this configuration can never produce a token in this run. */
        final OAuth2Exception permanent;
        final OAuth2Exception notLoggedIn;
        final OAuth2Exception badArguments;

        Registration(OAuth2Settings settings, OAuth2Exception permanent) {
            this.settings = settings;
            this.permanent = permanent;
            notLoggedIn = new OAuth2Exception(settings.refName, 0, "not_logged_in");
            badArguments = new OAuth2Exception(settings.refName, 0, "invalid_config");
        }
    }

    /** One virtual user's scripted PKCE login, kept in its JMeter variables. */
    private static final class Scripted {
        final TokenCache cache = new TokenCache(System::currentTimeMillis);
        String url;
        String state;
        String verifier;
        String redirect;
        OAuth2Exception failure;
        boolean loggedIn;
    }

    private OAuth2Registry() {
    }

    static void clear() {
        REGISTRATIONS.clear();
        UNKNOWN.clear();
        CACHE.clear();
    }

    /** Called at test start. Interactive and device logins happen here. Never throws. */
    static void register(OAuth2Settings s, OAuth2Exception invalid, Consumer<String> printer) {
        if (s.refName.isEmpty()) {
            LOG.error("OAuth2 Token element without a refName is ignored");
            return;
        }
        if (REGISTRATIONS.containsKey(s.refName)) {
            invalid = new OAuth2Exception(s.refName, 0, "duplicate_ref");
        }
        try {
            if (invalid == null) {
                s.validate();
                if (s.grantType.equals(OAuth2Settings.INTERACTIVE)) {
                    CACHE.seed(CacheKey.of(s), LoopbackLogin.run(s, CLIENT, printer));
                } else if (s.grantType.equals(OAuth2Settings.DEVICE)) {
                    CACHE.seed(CacheKey.of(s), DeviceLogin.run(s, CLIENT, printer));
                }
            }
        } catch (OAuth2Exception e) {
            invalid = e;
        } catch (RuntimeException e) { // anything thrown from here would abort the whole test
            invalid = new OAuth2Exception(s.refName, 0, "internal_error", e);
        }
        if (invalid != null) {
            invalid.claimLog();
            LOG.error("{}{}", invalid.getMessage(), cause(invalid));
        }
        REGISTRATIONS.put(s.refName, new Registration(s, invalid));
    }

    /** The exception class names the reason (TLS, DNS, ...) without quoting any data. */
    public static String cause(Throwable e) {
        return e.getCause() == null ? "" : " (" + e.getCause().getClass().getSimpleName() + ")";
    }

    private static Registration registration(String refName) throws OAuth2Exception {
        Registration r = REGISTRATIONS.get(refName);
        if (r == null) {
            throw UNKNOWN.computeIfAbsent(refName, n -> new OAuth2Exception(n, 0, "unknown_ref"));
        }
        if (r.permanent != null) {
            throw r.permanent;
        }
        return r;
    }

    /** The current access token; {@code username}/{@code password} are null or a per-user override. */
    public static String token(String refName, String username, String password) throws OAuth2Exception {
        Registration r = registration(refName);
        OAuth2Settings s = r.settings;
        if (username != null) {
            if (!s.grantType.equals(OAuth2Settings.PASSWORD)) {
                throw r.badArguments;
            }
            s = s.forUser(username, password);
        }
        if (s.grantType.equals(OAuth2Settings.SCRIPTED)) {
            Scripted user = scripted(r);
            if (!user.loggedIn) {
                throw user.failure != null ? user.failure : r.notLoggedIn;
            }
            return cached(user.cache, s);
        }
        return cached(CACHE, s);
    }

    private static String cached(TokenCache cache, OAuth2Settings s) throws OAuth2Exception {
        return cache.accessToken(CacheKey.of(s), () -> initial(s), old -> renew(s, old));
    }

    private static Token initial(OAuth2Settings s) throws OAuth2Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("grant_type", s.grantType);
        if (s.grantType.equals(OAuth2Settings.PASSWORD)) {
            params.put("username", s.username);
            params.put("password", s.password);
        } else if (s.grantType.equals(OAuth2Settings.REFRESH_TOKEN)) {
            params.put("refresh_token", s.refreshToken);
            return CLIENT.request(s, params).withRefreshToken(s.refreshToken);
        } else if (!s.grantType.equals(OAuth2Settings.CLIENT_CREDENTIALS)) {
            throw new OAuth2Exception(s.refName, 0, "not_logged_in");
        }
        return CLIENT.request(s, params);
    }

    private static Token renew(OAuth2Settings s, Token old) throws OAuth2Exception {
        boolean repeatable = s.grantType.equals(OAuth2Settings.CLIENT_CREDENTIALS)
                || s.grantType.equals(OAuth2Settings.PASSWORD);
        if (old.refreshToken == null) {
            if (repeatable) {
                return initial(s);
            }
            throw new OAuth2Exception(s.refName, 0, "no_refresh_token");
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("grant_type", OAuth2Settings.REFRESH_TOKEN);
        params.put("refresh_token", old.refreshToken);
        try {
            return CLIENT.request(s, params).withRefreshToken(old.refreshToken);
        } catch (OAuth2Exception e) {
            if (repeatable && e.error().equals("invalid_grant")) {
                return initial(s);
            }
            throw e;
        }
    }

    private static Registration scriptedRegistration(String refName) throws OAuth2Exception {
        Registration r = registration(refName);
        if (!r.settings.grantType.equals(OAuth2Settings.SCRIPTED)) {
            throw r.badArguments;
        }
        return r;
    }

    private static Scripted scripted(Registration r) throws OAuth2Exception {
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        if (variables == null) {
            throw r.notLoggedIn;
        }
        String name = SCRIPTED_VARIABLE + r.settings.refName;
        Object user = variables.getObject(name);
        if (user == null) {
            user = new Scripted();
            variables.putObject(name, user);
        }
        return (Scripted) user;
    }

    /** The authorization URL of this user's pending login; the same one until it is exchanged. */
    public static String authUrl(String refName) throws OAuth2Exception {
        Registration r = scriptedRegistration(refName);
        Scripted user = scripted(r);
        if (user.url == null) {
            user.state = Pkce.random();
            user.verifier = Pkce.random();
            user.url = Pkce.authorizationUrl(r.settings, r.settings.redirectUri, user.state, user.verifier);
        }
        return user.url;
    }

    /** Exchanges the final redirect URL; repeating a URL repeats the outcome without a new request. */
    public static String exchange(String refName, String redirectUrl) throws OAuth2Exception {
        Registration r = scriptedRegistration(refName);
        OAuth2Settings s = r.settings;
        Scripted user = scripted(r);
        if (!redirectUrl.equals(user.redirect)) {
            Map<String, String> query = Pkce.query(redirectUrl);
            if (user.url == null || !user.state.equals(query.get("state"))) {
                throw new OAuth2Exception(refName, 0, "state_mismatch");
            }
            user.redirect = redirectUrl;
            user.url = null; // the login attempt is over, whatever the outcome
            user.loggedIn = false;
            user.failure = null;
            user.cache.clear();
            try {
                user.cache.seed(CacheKey.of(s),
                        CLIENT.request(s, Pkce.codeGrant(s, query, s.redirectUri, user.verifier)));
                user.loggedIn = true;
            } catch (OAuth2Exception e) {
                user.failure = e;
            }
        }
        if (!user.loggedIn) {
            throw user.failure;
        }
        return cached(user.cache, s);
    }
}
