import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {runInNewContext} from 'node:vm';
import {k6RuntimePlugin} from './plugin.ts';

const source=k6RuntimePlugin([],1000,true);
assert.equal(source,k6RuntimePlugin([],1000,true));
assert.ok(source.includes('/v3/control'));
assert.ok(!k6RuntimePlugin(['book'],1000).includes('/v3/control'));
const env={MINIPERF_RUNTIME_PORT:'3456',MINIPERF_RUNTIME_TOKEN:'x'.repeat(43),MINIPERF_RUNTIME_PROTOCOL:'3'};
const options={},frames=[],calls=[],terminals=[];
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
    if(frame.kind==='terminal')terminals.push(frame);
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

// A rejected observation still identifies both unvisited branches.
control.splice(1,control.length-1,{kind:'if',id:'ready',path:'steps[1]',children:{then:[request('buy')],else:[request('wait')]}});
assert.throws(()=>runtime.runControls(control,1,1,()=>({status:200,body:'secret',headers:{'X-CSRF':'secret'},request:{headers:{}}})),/rejected/);
assert.deepEqual(Array.from(terminals.at(-1).skippedSlots),['then','else']);
// Each body visit inherits its parent but gets a fresh writable scope.
const rootScope={values:{outer:'kept'},fork(){return {values:{...this.values},fork:this.fork};}};
const seen=[];
value=false;
const loop=[{kind:'until',id:'loop',path:'steps[0]',maxAttempts:2,intervalMs:0,children:{steps:[request('capture')]},refresh:{}}];
let observations=0;
// Override decisions by using a separate runner for the repeated loop.
const scoped=runInNewContext(source.replace(/^import .*;$/gm,'').replace(/^export /gm,'')+'\n({runControls,runtimeThresholds})',{
  __ENV:env,crypto:{randomBytes},exec:{test:{options,abort(){throw Error('rejected');}}},sleep(){},check:()=>true,
  http:{CookieJar:class {},post(_url,payload){const f=JSON.parse(payload);return {status:200,body:JSON.stringify(f.kind==='observation'?{schemaVersion:3,kind:'decision',observationId:f.observationId,value:++observations===2}:{schemaVersion:3,kind:'acknowledgement'})};}}
});
scoped.runControls(loop,1,1,(node,_deadline,scope)=>{
  if(node.kind==='request') { seen.push({...scope.values}); scope.values.item='local'; }
  return {status:200,body:'ok',headers:{},request:{headers:{}}};
},rootScope);
assert.deepEqual(seen,[{outer:'kept'},{outer:'kept'}]);
assert.deepEqual(rootScope.values,{outer:'kept'});
// A final false wait or until decision exhausts only after acknowledgement.
for(const kind of ['waitFor','until']){
  const children=kind==='until'?{steps:[request('body')]}:{};
  const items=[{kind,id:'poll',path:'steps[0]',maxAttempts:1,refresh:{},children}];
  for(const [decision,exhausted] of [[false,true],['invalid',undefined],[true,undefined]]){
    value=decision;
    const runPoll=()=>runtime.runControls(items,1,1,()=>({status:200,body:'ok',headers:{},request:{headers:{}}}));
    if(decision===true)runPoll();
    else assert.throws(runPoll,/rejected/);
    const terminal=terminals.at(-1);
    assert.equal(terminal.exhausted,exhausted);
    assert.equal(terminal.outcome,decision===true?'passed':'operational_failure');
    assert.equal(terminal.bodyCount,kind==='until'?1:0);
  }
}
// An assertion inside a bounded loop must use only the remaining budget.
let clock=99, postTimeout;
const assertion=runInNewContext(k6RuntimePlugin(['assertion'],1000,true).replace(/^import .*;$/gm,'').replace(/^export /gm,'')+'\n({evaluate,runtimeThresholds})',{
  __ENV:env,crypto:{randomBytes},Date:{now:()=>clock},
  exec:{vu:{idInTest:1},scenario:{iterationInTest:0,name:'shop'},test:{options,abort(){throw Error('rejected');}}},
  check:()=>true,fail(){throw Error('failed');},http:{CookieJar:class {},post(_url,_payload,opts){
    postTimeout=opts.timeout; clock=101;
    return {status:200,body:'{"outcome":"pass"}',headers:{'X-MiniPerf-Attempt':opts.headers['X-MiniPerf-Attempt']}};
  }}
});
options.thresholds=assertion.runtimeThresholds;
assert.throws(()=>assertion.evaluate('assertion',{status:200,body:'ok',headers:{},request:{headers:{},method:'GET'}},0,'shop',undefined,100),/rejected/);
assert.equal(postTimeout,'1ms');

// A runtime request requires its own v2 grant before the application call.
assert.doesNotMatch(k6RuntimePlugin(['check'],1000),/\/v2\/authorize/);
assert.throws(()=>k6RuntimePlugin(['check'],1000,false,['check']));
assert.throws(()=>k6RuntimePlugin([],1000,false,['bad name']));
const grants=k6RuntimePlugin([],1000,false,['order']);
const attempts=[],checks=[];
const step={id:'order',method:'GET',url:'https://example.test/orders',status:200};
const approval='{"outcome":"authorized"}';
let body=approval,status=200,stale=false;
env.MINIPERF_RUNTIME_PROTOCOL='2';
const grant=runInNewContext(grants.replace(/^import .*;$/gm,'').replace(/^export /gm,'')+'\n({authorize,runtimeThresholds})',{
  __ENV:env,crypto:{randomBytes},exec:{vu:{idInTest:2},test:{options,abort(){throw Error('rejected');}}},
  check(value,names,tags){checks.push([Object.keys(names)[0],tags.miniperf_internal]);return true;},
  http:{CookieJar:class {},post(url,payload,{headers,tags,redirects}){
    assert.equal(url,'http://127.0.0.1:3456/v2/authorize');
    assert.equal(headers.Authorization,'Bearer '+env.MINIPERF_RUNTIME_TOKEN);
    assert.equal(headers['Content-Type'],'application/json');
    assert.equal(tags.miniperf_internal,'runtime');
    assert.equal(redirects,0);
    assert.deepEqual(JSON.parse(payload),{stepId:'order',scenario:'shop',vu:2,iteration:0,method:'GET',
      url:step.url,status:200,followRedirects:false});
    const attempt=headers['X-MiniPerf-Attempt'];
    assert.match(attempt,/^[a-f0-9]{32}$/);
    attempts.push(attempt);
    return {status,body,headers:{'X-Miniperf-Attempt':stale?attempts[0]:attempt}};
  }},
});
options.thresholds=grant.runtimeThresholds;
const authorize=()=>grant.authorize(step,0,'shop');
authorize();
assert.deepEqual(checks,[['MiniPerf runtime order','runtime']]);
for(const bad of ['{"outcome":"pass"}','{"outcome":"denied","outcome":"authorized"}','{"outcome":"authorized","more":true}']){
  body=bad;
  assert.throws(authorize,/rejected/);
}
body=approval;
status=307;
assert.throws(authorize,/rejected/);
status=200;
stale=true;
assert.throws(authorize,/rejected/);
assert.equal(attempts.length,6);
assert.equal(new Set(attempts).size,6);
env.MINIPERF_RUNTIME_PROTOCOL='1';
assert.throws(authorize,/rejected/);
assert.equal(attempts.length,6);

// Evidence rules for bounded checks, on a runtime whose bridge answers per frame kind.
function bridge(reply){
  const sent=[];
  const bridgeRuntime=runInNewContext(source.replace(/^import .*;$/gm,'').replace(/^export /gm,'')+'\n({runControls,runtimeThresholds})',{
    __ENV:{...env,MINIPERF_RUNTIME_PROTOCOL:'3'},crypto:{randomBytes},exec:{test:{options,abort(){throw Error('rejected');}}},sleep(){},check:()=>true,
    http:{CookieJar:class {},post(_url,payload){
      const f=JSON.parse(payload);sent.push(f);
      return reply(f)??{status:200,body:JSON.stringify(f.kind==='observation'?{schemaVersion:3,kind:'decision',observationId:f.observationId,value:true}:{schemaVersion:3,kind:'acknowledgement'})};
    }}
  });
  options.thresholds=bridgeRuntime.runtimeThresholds;
  return {run:(items,response)=>bridgeRuntime.runControls(items,1,1,()=>response),sent};
}
const gate=[{kind:'waitFor',id:'poll',path:'steps[0]',maxAttempts:1,refresh:{},children:{}}];
const evidenceOf=(method,headers,body='',contentType='text/html')=>({status:200,body,headers:{'Content-Type':contentType},request:{method,headers}});
{
  // A HEAD reply is bodyless and its type belongs to the resource, so it is not unsupported evidence.
  const head=bridge(()=>undefined);
  head.run(gate,evidenceOf('HEAD',{}));
  assert.equal(head.sent.find(f=>f.kind==='observation').evidence.body,'');
  assert.throws(()=>bridge(()=>undefined).run(gate,evidenceOf('GET',{})),/rejected/);
  assert.throws(()=>bridge(()=>undefined).run(gate,evidenceOf('HEAD',{},'x')),/rejected/);
}
for(const [name,field] of [['Cookie','sid=sk-91d7; theme=dark'],['Set-Cookie','sid=sk-91d7; Path=/; HttpOnly, lang=en; Path=/']]){
  // Cookie values travel in raw headers, not only in the cookie jar.
  const headers=name==='Set-Cookie'?{[name]:field}:{};
  const requestHeaders=name==='Cookie'?{[name]:field}:{};
  const response=body=>({status:200,body,headers:{'Content-Type':'text/plain',...headers},request:{method:'GET',headers:requestHeaders}});
  assert.throws(()=>bridge(()=>undefined).run(gate,response('sk-91d7')),/rejected/);
  bridge(()=>undefined).run(gate,response('ready'));
}
{
  // A refused visit-start still reports every skipped slot. It never opens a visit silently.
  const refused=bridge(f=>f.kind==='visit-start'?{status:500,body:''}:undefined);
  const branch=[{kind:'if',id:'ready',path:'steps[0]',children:{then:[],else:[]}}];
  assert.throws(()=>refused.run(branch,evidenceOf('GET',{},'ok','text/plain')),/rejected/);
  const terminal=refused.sent.at(-1);
  assert.equal(terminal.kind,'terminal');
  assert.equal(terminal.outcome,'operational_failure');
  assert.equal(terminal.observationId,null);
  assert.deepEqual(Array.from(terminal.skippedSlots),['then','else']);
}
