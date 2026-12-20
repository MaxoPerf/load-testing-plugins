import assert from 'node:assert/strict';
import test from 'node:test';
import { jmeterRuntimePlugin } from './plugin.ts';

test('control-only plans require explicit negotiation and keep legacy assertions isolated', () => {
  const legacy=jmeterRuntimePlugin(['order'],5000);
  assert.throws(()=>jmeterRuntimePlugin([],5000));
  assert.doesNotMatch(legacy,/aiControlV1|\/v3\/control/);
  const control=jmeterRuntimePlugin([],5000,{},true);
  assert.match(control,/aiControlV1/);
  assert.match(control,/\/v3\/control/);
  assert.equal(control,jmeterRuntimePlugin([],5000,{},true));
  assert.throws(()=>jmeterRuntimePlugin([],0,{},true));
  assert.throws(()=>jmeterRuntimePlugin(['bad name'],5000,{},true));
});

test('the v3 worker rejects untyped decisions and closes exhausted visits separately',()=>{
  const worker=jmeterRuntimePlugin(['stock'],5000,{},true);
  assert.match(worker,/isTextual\(\)/);
  assert.match(worker,/operational_failure/);
  assert.match(worker,/isBoolean\(\)/);
});

test('saved decisions retain boolean and label types for repeated reads',()=>{
  const worker=jmeterRuntimePlugin([],5000,{},true);
  assert.ok(worker.includes('value instanceof String'));
  assert.ok(worker.includes('value instanceof Boolean'));
  assert.ok(worker.includes('value == command.equals'));
});

test('request authorization opts into v2 independently of response assertions', () => {
  const authorize = jmeterRuntimePlugin([], 5000, {}, false, true);
  assert.match(authorize, /\/v2\/authorize/);
  assert.doesNotMatch(authorize, /\/v3\/control/);
  assert.doesNotMatch(jmeterRuntimePlugin(['stock'], 5000), /\/v2\/authorize/);
  const combined = jmeterRuntimePlugin([], 5000, {}, true, true);
  assert.match(combined, /\/v2\/authorize/);
  assert.match(combined, /\/v3\/control/);
  assert.match(combined, /Math.min\(5000L, remaining\(\)\)/);
});
