package com.maxoperf.jmeter.oauth2.functions;

import com.maxoperf.jmeter.oauth2.OAuth2Exception;
import com.maxoperf.jmeter.oauth2.OAuth2Registry;
import java.util.Collection;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.InvalidVariableException;

/** {@code ${__maxoperfOAuth2Token(refName[,username,password])}}: the access token, or empty. */
public class TokenFunction extends OAuth2Function {
    public TokenFunction() {
        super("__maxoperfOAuth2Token", "Reference name of the OAuth2 Token element",
                "Username (optional, password grant)", "Password (optional, password grant)");
    }

    @Override
    void check(Collection<CompoundVariable> values) throws InvalidVariableException {
        checkParameterCount(values, 1, 3);
        if (values.size() == 2) {
            throw new InvalidVariableException(getReferenceKey() + " takes a username and a password, or neither");
        }
    }

    @Override
    String value(String[] arguments) throws OAuth2Exception {
        boolean perUser = arguments.length == 3;
        // People write a space after the comma. The password is passed exactly as given.
        return OAuth2Registry.token(arguments[0], perUser ? arguments[1].trim() : null,
                perUser ? arguments[2] : null);
    }
}
