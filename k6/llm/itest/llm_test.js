// Integration script, run by test.sh with a real k6 binary against the testkit mock server.
// MODE: unset = checks, "pairing" = mixed traffic for the CSV check, "interrupt" = stopped mid-call.
import { check } from 'k6';
import http from 'k6/http';
import exec from 'k6/execution';
import { request } from 'k6/x/maxoperf-llm';

const mock = __ENV.MOCK;
const bases = { openai: `${mock}/openai/v1`, anthropic: `${mock}/anthropic` };
const messages = [{ role: 'user', content: 'hi' }];
const mode = __ENV.MODE || 'checks';

const scenarios = {
  checks: { executor: 'shared-iterations', vus: 1, iterations: 1 },
  pairing: { executor: 'per-vu-iterations', vus: 4, iterations: 3 },
  interrupt: { executor: 'constant-vus', vus: 2, duration: '1s', gracefulStop: '0s' },
};
export const options = {
  scenarios: { [mode]: scenarios[mode] },
  thresholds: mode === 'checks' ? { checks: ['rate==1'] } : {},
};

function call(model, more = {}) {
  return request(
    Object.assign({ provider: 'openai', baseURL: bases.openai, apiKey: __ENV.LLM_API_KEY, model, messages }, more),
  );
}

const expected = {
  'mock-ok': { ok: true, errorCode: null, content: 't0 t1 t2 t3 t4 ', output: 5 },
  'mock-no-usage': { ok: true, errorCode: null, content: 't0 t1 t2 t3 t4 ' },
  'mock-no-tokens': { ok: true, errorCode: null, content: '' },
  'mock-truncated': { ok: false, errorCode: 'stream_truncated', content: 't0 t1 ' },
  'mock-error-event': { ok: false, errorCode: 'provider_error', content: 't0 ' },
  'mock-reasoning': { ok: true, errorCode: null, content: 't1 t2 t3 t4 ', output: 5 },
  'mock-tool-call': { ok: true, errorCode: null, content: '', output: 5 },
};

function checks() {
  for (const provider of Object.keys(bases)) {
    const target = { provider, baseURL: bases[provider] };
    for (const [model, want] of Object.entries(expected)) {
      const r = call(model, target);
      const label = `${provider} ${model}`;
      check(r, {
        [`${label} outcome`]: () => r.ok === want.ok && r.errorCode === want.errorCode && r.status === 200,
        [`${label} content`]: () => r.content === want.content,
        [`${label} usage`]: () =>
          r.output_tokens === want.output && r.input_tokens === (want.output ? 7 : undefined),
        [`${label} duration`]: () => r.duration_ms > 0,
      });
      if (model === 'mock-ok') {
        check(r, {
          [`${label} ttft`]: () => r.ttft_ms > 50 && r.ttft_ms < 350,
          [`${label} inter token latency`]: () => r.inter_token_latency_ms > 20 && r.inter_token_latency_ms < 150,
          [`${label} rate`]: () => r.output_tokens_per_second > 1,
        });
      }
    }
    const failed = call('mock-http-500', target);
    check(failed, { [`${provider} http_500`]: (r) => !r.ok && r.errorCode === 'http_500' && r.status === 500 });
    const hung = call('mock-hang', Object.assign({ timeout: '1s' }, target));
    check(hung, {
      [`${provider} hang`]: (r) => r.errorCode === 'timeout' && r.duration_ms >= 900 && r.ttft_ms === undefined,
    });
  }
  const unreachable = call('mock-ok', { baseURL: 'http://10.255.255.1/v1', timeout: '1s' });
  check(unreachable, { 'connect timeout': (r) => r.errorCode === 'timeout' && r.status === 0 });
}

function pairing() {
  call('mock-ok', { name: 'llm-ok' });
  http.get(`${mock}/oauth/stats`, { tags: { name: 'native' } });
  call('mock-http-500', { name: 'llm-500' });
  call('mock-truncated', { name: 'llm-truncated' });
  call('mock-ok', { name: 'chat,"comma"' });
  call('mock-ok', { name: 'llm-ttft', ttftRow: true });
}

function interrupt() {
  console.log(`calling ${exec.vu.idInTest}`);
  call('mock-hang');
  console.log('the call returned'); // must not be reached with ok results
}

export default function () {
  ({ checks, pairing, interrupt })[mode]();
}
