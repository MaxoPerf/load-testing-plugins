package com.maxoperf.jmeter.oauth2.functions;

import com.maxoperf.jmeter.oauth2.OAuth2Exception;
import com.maxoperf.jmeter.oauth2.OAuth2Registry;
import java.util.Collection;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.InvalidVariableException;

/** {@code ${__maxoperfOAuth2AuthUrl(refName)}}: this user's scripted PKCE authorization URL. */
public class AuthUrlFunction extends OAuth2Function {
    public AuthUrlFunction() {
        super("__maxoperfOAuth2AuthUrl", "Reference name of the OAuth2 Token element");
    }

    @Override
    void check(Collection<CompoundVariable> values) throws InvalidVariableException {
        checkParameterCount(values, 1);
    }

    @Override
    String value(String[] arguments) throws OAuth2Exception {
        return OAuth2Registry.authUrl(arguments[0]);
    }
}
