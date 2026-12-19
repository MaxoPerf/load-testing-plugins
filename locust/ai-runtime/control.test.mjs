import assert from 'node:assert/strict';
import {locustRuntimePlugin} from './plugin.ts';

assert.throws(()=>locustRuntimePlugin([],1000));
assert.throws(()=>locustRuntimePlugin(['bad name'],1000,true));
assert.throws(()=>locustRuntimePlugin([],0,true));
assert.doesNotMatch(locustRuntimePlugin(['book'],1000),/aiControlV1|\/v3\/control/);
const source=locustRuntimePlugin([],1000,true);
assert.equal(source,locustRuntimePlugin([],1000,true));
for(const marker of ['aiControlV1','/v3/control','run_controls(','secrets.token_hex(16)','object_pairs_hook='])
  assert.ok(source.includes(marker));
