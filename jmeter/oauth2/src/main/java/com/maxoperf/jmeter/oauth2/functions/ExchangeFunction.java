package com.maxoperf.jmeter.oauth2.functions;

import com.maxoperf.jmeter.oauth2.OAuth2Exception;
import com.maxoperf.jmeter.oauth2.OAuth2Registry;
import java.util.Collection;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.InvalidVariableException;

/** {@code ${__maxoperfOAuth2Exchange(refName,redirectUrl)}}: exchanges the code, returns the token. */
public class ExchangeFunction extends OAuth2Function {
    public ExchangeFunction() {
        super("__maxoperfOAuth2Exchange", "Reference name of the OAuth2 Token element",
                "Final redirect URL (with code and state)");
    }

    @Override
    void check(Collection<CompoundVariable> values) throws InvalidVariableException {
        checkParameterCount(values, 2);
    }

    @Override
    String value(String[] arguments) throws OAuth2Exception {
        return OAuth2Registry.exchange(arguments[0], arguments[1].trim());
    }
}
