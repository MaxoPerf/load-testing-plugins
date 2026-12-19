import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {runInNewContext} from 'node:vm';
import {k6RuntimePlugin} from './plugin.ts';

const source=k6RuntimePlugin([],1000,true);
assert.equal(source,k6RuntimePlugin([],1000,true));
assert.ok(source.includes('/v3/control'));
assert.ok(!k6RuntimePlugin(['book'],1000).includes('/v3/control'));
const env={MINIPERF_RUNTIME_PORT:'3456',MINIPERF_RUNTIME_TOKEN:'x'.repeat(43),MINIPERF_RUNTIME_PROTOCOL:'3'};
const options={},frames=[],calls=[];
let value=false;
const runtime=runInNewContext(source.replace(/^import .*;$/gm,'').replace(/^export /gm,'')+'\n({runControls,runtimeThresholds})',{
  __ENV:env,crypto:{randomBytes},exec:{test:{options,abort(){throw Error('rejected');}}},
  check:()=>true, http:{CookieJar:class {},post(url,payload,{headers,tags,redirects}){
    assert.equal(url,'http://127.0.0.1:3456/v3/control');
    assert.ok(headers.Authorization==='Bearer '+env.MINIPERF_RUNTIME_TOKEN);
    assert.equal(tags.miniperf_internal,'runtime');
    assert.equal(redirects,0);
    const frame=JSON.parse(payload);
    frames.push(frame.kind);
    const body=frame.kind==='observation'?
      {schemaVersion:3,kind:'decision',observationId:frame.observationId,value}:
      {schemaVersion:3,kind:'acknowledgement'};
    return {status:200,body:JSON.stringify(body)};
  }},
});
options.thresholds=runtime.runtimeThresholds;
const request=stepId=>({kind:'request',stepId});
const control=[request('order'),{kind:'if',id:'ready',path:'steps[1]',children:{then:[request('buy')],else:[request('wait')]}}];
const run=()=>runtime.runControls(control,1,1,node=>{
  calls.push(node.stepId);
  return {status:202,body:'pending',headers:{},request:{headers:{}}};
});
run();
assert.deepEqual(calls,['order','wait']);
assert.deepEqual(frames,['handshake','visit-start','observation','acknowledgement','terminal']);
value='false';
assert.throws(run,/rejected/);
env.MINIPERF_RUNTIME_PROTOCOL='2';
assert.throws(run,/rejected/);
assert.deepEqual(calls,['order','wait','order']);
env.MINIPERF_RUNTIME_PROTOCOL='3';
value='pending';
control.splice(1,1,{kind:'decide',id:'state',path:'steps[1]',labels:['ready','pending'],destination:'state',children:{}},
  {kind:'ifValue',variable:'state',equals:'pending',children:{then:[request('saved')]}});
run();
assert.deepEqual(calls.slice(-2),['order','saved']);
