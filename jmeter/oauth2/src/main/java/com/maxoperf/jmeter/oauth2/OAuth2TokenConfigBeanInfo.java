package com.maxoperf.jmeter.oauth2;

import java.beans.PropertyDescriptor;
import org.apache.jmeter.testbeans.BeanInfoSupport;
import org.apache.jmeter.testbeans.gui.TypeEditor;

/** GUI description of {@link OAuth2TokenConfig}; JMeter renders the form from it. */
public class OAuth2TokenConfigBeanInfo extends BeanInfoSupport {
    public OAuth2TokenConfigBeanInfo() {
        super(OAuth2TokenConfig.class);
        createPropertyGroup("token", new String[] {
            "refName", "grantType", "tokenUrl", "clientId", "clientSecret", "clientAuth", "scope", "audience",
        });
        createPropertyGroup("grant", new String[] {
            "username", "password", "refreshToken", "authorizationUrl", "redirectUri",
            "interactiveTimeoutSeconds", "deviceAuthorizationUrl", "extraParams",
        });
        describe(property("refName"), "");
        describe(property("grantType"), OAuth2Settings.CLIENT_CREDENTIALS)
                .setValue(TAGS, OAuth2Settings.GRANTS.toArray(new String[0]));
        describe(property("tokenUrl"), "");
        describe(property("clientId"), "");
        describe(property("clientSecret", TypeEditor.PasswordEditor), "");
        describe(property("clientAuth"), "basic").setValue(TAGS, new String[] {"basic", "post"});
        describe(property("scope"), "");
        describe(property("audience"), "");
        describe(property("username"), "");
        describe(property("password", TypeEditor.PasswordEditor), "");
        describe(property("refreshToken", TypeEditor.PasswordEditor), "");
        describe(property("authorizationUrl"), "");
        describe(property("redirectUri"), "");
        describe(property("interactiveTimeoutSeconds"), "300");
        describe(property("deviceAuthorizationUrl"), "");
        describe(property("extraParams", TypeEditor.TextAreaEditor), "").setValue(MULTILINE, Boolean.TRUE);
    }

    private static PropertyDescriptor describe(PropertyDescriptor property, Object defaultValue) {
        property.setValue(NOT_UNDEFINED, Boolean.TRUE);
        property.setValue(DEFAULT, defaultValue);
        return property;
    }
}
