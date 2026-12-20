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
