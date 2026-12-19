import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {playwrightRuntimePlugin,nodeControlPlugin} from './plugin.ts';

const options={origin:'https://shop.example',runtimeModule:'./journey/runtime.js',playwrightModule:'playwright-core'};
const steps=[{kind:'go',url:options.origin+'/'},{kind:'if',node:{id:'stock',path:'steps[1]',children:['then']},
  then:[{kind:'click',selector:'#buy'}],else:[],hasElse:false}];

test('the generated module is deterministic and negotiates before launching Chromium',()=>{
  const script=playwrightRuntimePlugin(steps,options);
  assert.equal(script,playwrightRuntimePlugin(steps,options));
  assert.ok(script.includes(nodeControlPlugin()));
  assert.ok(script.indexOf("await frame('handshake'")>=0);
  assert.match(script,/MINIPERF_RUNTIME_SAMPLES==='1'/);
  assert.ok(script.indexOf("await frame('handshake'")<script.indexOf('chromium.launch('));
  const result=spawnSync(process.execPath,['--input-type=module','--check'],{input:script});
  assert.equal(result.status,0,String(result.stderr));
  assert.throws(()=>playwrightRuntimePlugin(steps,{...options,origin:'file:///'}));
});
