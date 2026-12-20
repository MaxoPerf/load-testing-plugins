import assert from 'node:assert/strict';
import {test} from 'node:test';
import {gatlingRuntimePlugin as generate} from './plugin.ts';

test('control-only plans negotiate version 3 and legacy simulations stay unchanged',()=>{
  const source=generate([],10000,{},true);
  assert.equal(source,generate([],10000,{},true));
  assert.match(source,/aiControlV1/);
  assert.match(source,/\/v3\/control/);
  assert.match(source,/FAIL_ON_READING_DUP_TREE_KEY/);
  assert.match(source,/X-MiniPerf-Redacted/);
  assert.doesNotMatch(generate(['delivery'],10000),/aiControlV1|\/v3\/control|X-MiniPerf-Redacted/);
  assert.throws(()=>generate(['bad id'],10000,{},true));
  assert.throws(()=>generate([],0,{},true));
});

test('request plans require authorization and combined plans negotiate control protocol',()=>{
  for(const checks of [[],['receipt']]){
    const source=generate(checks,10000,{},false,true);
    assert.match(source,/\/v2\/authorize/);
    assert.match(source,/require\("2".equals\(version\)\)/);
    assert.doesNotMatch(source,/\/v3\/control/);
  }
  assert.doesNotMatch(generate(['receipt'],10000),/\/v2\/authorize/);
  const combined=generate([],10000,{},true,true);
  assert.match(combined,/require\("3".equals\(version\)\)/);
  assert.match(combined,/\/v2\/authorize/);
  assert.match(combined,/\/v3\/control/);
});
