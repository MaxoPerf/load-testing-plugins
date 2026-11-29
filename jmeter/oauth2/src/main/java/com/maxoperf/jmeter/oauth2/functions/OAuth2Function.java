package com.maxoperf.jmeter.oauth2.functions;

import com.maxoperf.jmeter.oauth2.OAuth2Exception;
import com.maxoperf.jmeter.oauth2.OAuth2Registry;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.AbstractFunction;
import org.apache.jmeter.functions.InvalidVariableException;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.Sampler;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Common part of the functions. Instances are shared by threads: only the parsed parameters are
 * state. A function cannot fail a sample, so a failure is left in the thread's variables for the
 * config element's assertion.
 */
public abstract class OAuth2Function extends AbstractFunction {
    public static final String FAILURE_VARIABLE = "maxoperf.oauth2.failure";
    private static final Logger LOG = LoggerFactory.getLogger(OAuth2Function.class);

    private final String key;
    private final List<String> description;
    private Object[] parameters = new Object[0];

    OAuth2Function(String key, String... description) {
        this.key = key;
        this.description = Arrays.asList(description);
    }

    @Override
    public String getReferenceKey() {
        return key;
    }

    @Override
    public List<String> getArgumentDesc() {
        return description;
    }

    @Override
    public void setParameters(Collection<CompoundVariable> values) throws InvalidVariableException {
        check(values);
        parameters = values.toArray();
    }

    abstract void check(Collection<CompoundVariable> values) throws InvalidVariableException;

    abstract String value(String[] arguments) throws OAuth2Exception;

    @Override
    public String execute(SampleResult previousResult, Sampler currentSampler) {
        String[] arguments = new String[parameters.length];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = ((CompoundVariable) parameters[i]).execute();
        }
        arguments[0] = arguments[0].trim(); // the refName
        try {
            return value(arguments);
        } catch (OAuth2Exception e) {
            if (e.claimLog()) {
                LOG.warn("{}{}", e.getMessage(), OAuth2Registry.cause(e));
            }
            fail(e.getMessage());
        } catch (RuntimeException e) { // JMeter would swallow it and send the request as if all were well
            LOG.warn("OAuth2 function {} failed: {}", key, e.getClass().getName());
            fail("OAuth2 token error [" + arguments[0] + "]: status=0 error=internal_error");
        }
        return "";
    }

    private static void fail(String message) {
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        if (variables != null) {
            variables.putObject(FAILURE_VARIABLE, message);
        }
    }
}
