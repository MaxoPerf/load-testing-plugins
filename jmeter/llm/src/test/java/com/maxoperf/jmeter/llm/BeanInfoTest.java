package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.beans.PropertyDescriptor;
import org.apache.jmeter.gui.util.MenuFactory;
import org.apache.jmeter.testbeans.gui.TestBeanGUI;
import org.apache.jmeter.testelement.TestElement;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BeanInfoTest {
    @BeforeAll
    static void jmeter() {
        System.setProperty("java.awt.headless", "true");
        JMeterSupport.newVariables();
    }

    private static TestElement element(Class<?> type, String label) {
        TestBeanGUI gui = new TestBeanGUI(type);
        assertEquals(label, gui.getStaticLabel());
        assertTrue(gui.getMenuCategories().contains(MenuFactory.SAMPLERS));
        TestElement element = gui.createTestElement();
        gui.configure(element);
        gui.modifyTestElement(element);
        return element;
    }

    @Test
    void streamingSamplerElement() {
        TestElement element = element(LlmStreamingSampler.class, "LLM Streaming Request (MaxoPerf)");
        assertEquals("openai", element.getPropertyAsString("provider"));
        assertEquals("120", element.getPropertyAsString("timeoutSeconds"));
        assertTrue(element.getPropertyAsBoolean("includeUsage"));
    }

    @Test
    void ttftElement() {
        element(LlmTtftResultSampler.class, "LLM TTFT Result (MaxoPerf)");
    }

    @Test
    void everyPropertyIsLabelledAndHasAnAccessor() {
        PropertyDescriptor[] descriptors = new LlmStreamingSamplerBeanInfo().getPropertyDescriptors();
        int own = 0;
        for (PropertyDescriptor descriptor : descriptors) {
            if (descriptor.getWriteMethod() != null
                    && descriptor.getWriteMethod().getDeclaringClass() == LlmStreamingSampler.class) {
                own++;
            }
        }
        assertEquals(8, own);
        LlmStreamingSampler sampler = JMeterSupport.sampler("openai", "u", "m");
        sampler.setApiKey("k");
        sampler.setExtraBody("{}");
        sampler.setTimeoutSeconds("1");
        sampler.setIncludeUsage(false);
        assertEquals("openai,u,k,m,{},1,false", String.join(",", sampler.getProvider(), sampler.getBaseUrl(),
                sampler.getApiKey(), sampler.getModel(), sampler.getExtraBody(), sampler.getTimeoutSeconds(),
                String.valueOf(sampler.isIncludeUsage())));
        assertTrue(sampler.getMessages().startsWith("["));
    }
}
