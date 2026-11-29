package com.maxoperf.jmeter.llm;

import org.apache.jmeter.samplers.AbstractSampler;
import org.apache.jmeter.samplers.Entry;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.testbeans.TestBean;
import org.apache.jmeter.threads.JMeterContextService;

/**
 * Turns the TTFT of the previous LLM call into its own result row {@code <name> [ttft]}.
 * Returns {@code null} (no row) when the previous result is not a successful LLM call with a TTFT.
 */
public class LlmTtftResultSampler extends AbstractSampler implements TestBean {
    private static final long serialVersionUID = 1L;

    @Override
    public SampleResult sample(Entry entry) {
        SampleResult llm = JMeterContextService.getContext().getPreviousResult();
        // Identity: only the call that ran immediately before, on this thread, and only once.
        if (llm == null || llm != LlmStreamingSampler.LAST_WITH_TTFT.get() || !llm.isSuccessful()) {
            return null;
        }
        LlmStreamingSampler.LAST_WITH_TTFT.remove();
        long ttft = llm.getLatency();
        long start = llm.getStartTime();
        // The constructor takes the start or the end time depending on sampleresult.timestamp.start.
        SampleResult result = new SampleResult(llm.isStampedAtStart() ? start : start + ttft, ttft);
        result.setSampleLabel(llm.getSampleLabel() + " [ttft]");
        result.setLatency(ttft);
        result.setResponseCode("200");
        result.setResponseMessage("OK");
        result.setSuccessful(true);
        return result;
    }
}
