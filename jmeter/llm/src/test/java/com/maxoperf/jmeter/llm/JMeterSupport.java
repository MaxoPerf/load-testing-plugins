package com.maxoperf.jmeter.llm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.util.JMeterUtils;

/** Minimal in-process JMeter environment. */
final class JMeterSupport {
    static {
        try {
            Path properties = Files.createTempFile("jmeter", ".properties");
            JMeterUtils.loadJMeterProperties(properties.toString());
            JMeterUtils.setLocale(Locale.ENGLISH);
            Files.delete(properties);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private JMeterSupport() {
    }

    static JMeterVariables newVariables() {
        JMeterVariables variables = new JMeterVariables();
        JMeterContextService.getContext().setVariables(variables);
        return variables;
    }

    static LlmStreamingSampler sampler(String provider, String baseUrl, String model) {
        LlmStreamingSampler sampler = new LlmStreamingSampler();
        sampler.setName("chat");
        sampler.setProvider(provider);
        sampler.setBaseUrl(baseUrl);
        sampler.setModel(model);
        sampler.setMessages("[{\"role\":\"user\",\"content\":\"Say hello\"}]");
        return sampler;
    }
}
