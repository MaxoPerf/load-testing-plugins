package com.maxoperf.jmeter.llm;

import java.beans.PropertyDescriptor;
import org.apache.jmeter.testbeans.BeanInfoSupport;
import org.apache.jmeter.testbeans.gui.TypeEditor;

/** GUI description of {@link LlmStreamingSampler}; JMeter renders the form from it. */
public class LlmStreamingSamplerBeanInfo extends BeanInfoSupport {
    public LlmStreamingSamplerBeanInfo() {
        super(LlmStreamingSampler.class);
        createPropertyGroup("request", new String[] {
            "provider", "baseUrl", "apiKey", "model", "messages", "extraBody", "timeoutSeconds", "includeUsage",
        });
        describe(property("provider"), "openai").setValue(TAGS, new String[] {"openai", "anthropic"});
        describe(property("baseUrl"), "");
        describe(property("apiKey", TypeEditor.PasswordEditor), "");
        describe(property("model"), "");
        describe(property("messages", TypeEditor.TextAreaEditor), "[{\"role\":\"user\",\"content\":\"Say hello\"}]")
                .setValue(MULTILINE, Boolean.TRUE);
        describe(property("extraBody", TypeEditor.TextAreaEditor), "").setValue(MULTILINE, Boolean.TRUE);
        describe(property("timeoutSeconds"), "120");
        describe(property("includeUsage"), Boolean.TRUE);
    }

    private static PropertyDescriptor describe(PropertyDescriptor property, Object defaultValue) {
        property.setValue(NOT_UNDEFINED, Boolean.TRUE);
        property.setValue(DEFAULT, defaultValue);
        return property;
    }
}
