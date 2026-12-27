import {test} from 'node:test';
import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {runInNewContext} from 'node:vm';
import {spawnSync} from 'node:child_process';
import {k6BrowserRuntimePlugin} from './plugin.ts';

const origin='https://shop.example';
const steps=[{kind:'go',url:origin+'/'},{kind:'if',node:{id:'stock',path:'steps[1]'},hasElse:true,
  then:[{kind:'click',selector:'#buy'}],else:[{kind:'click',selector:'#wait'}]}];

function harness({startDelay=0,timeoutKind,changed=false,stale=false,mode,program=steps,replies=[false],failSelector,protocol='3',duplicateKind,lostTerminal=false,slowOrigin=false,slowTarget=false,afterClickUrl,detachedAfterClick=false,readinessFailure,refuseKind,jumpOnTerminal=false}={}) {
  const source=k6BrowserRuntimePlugin(program,origin,'function snapshot(){}',{user:2,iteration:3},mode);
  const answers=[...replies];let now=0,clicked=false,loading=false;
  const effects=[],frames=[],counts=[],timeouts=[];
  const page={
    mainFrame:()=>({url:()=>{if(slowOrigin&&frames.some(f=>f.kind==='visit-start'))now=100;return clicked&&afterClickUrl?afterClickUrl:origin+'/';}}),
    context:()=>({pages:()=>[page],close:async()=>{}}),
    goto:async url=>effects.push(url),
    locator:selector=>({click:async options=>{if(slowTarget){assert.equal(options.timeout,10);now=10;throw Error('action timed out');}if(selector===failSelector)throw Error('fixture action failed');assert.equal(loading,false);clicked=true;effects.push(selector);
      if(detachedAfterClick){loading=true;setImmediate(()=>{loading=false;});}}}),
    evaluate:async fn=>{
      const code=String(fn);
      if(code.includes('document.readyState')){
        if(readinessFailure==='deadline'){now+=30000;return false;}
        if(readinessFailure)throw Error(readinessFailure);
        if(loading)throw Error('Cannot find context with specified id');
        return true;
      }
      if(code.includes('querySelectorAll'))return {metadata:{viewport:{width:800,height:600},elements:[],masks:[]},destinations:[],ids:[]};
    },
    screenshot:async()=>{const image=new Uint8Array(24);if(changed&&frames.some(f=>f.kind==="observation"))image[0]=1;image[18]=3;image[19]=32;image[22]=2;image[23]=88;return image.buffer;},
  };
  const http={post(url,body,options){
    assert.equal(url,'http://127.0.0.1:3456/v3/control');
    assert.equal(options.headers.authorization,'Bearer token');
    assert.equal(options.tags.miniperf_internal,'runtime');
    const frame=JSON.parse(body);frames.push(frame);
    timeouts.push([frame.kind,options.timeout]);
    if(frame.kind==='visit-start')now+=startDelay;
    if(lostTerminal&&frame.kind==='terminal')throw Error('lost receipt');
    if(frame.kind===refuseKind)return {status:500,body:''};
    if(frame.kind===timeoutKind){now+=1e4;return {status:0,body:''};}
    const result=frame.kind==='observation'?{schemaVersion:3,kind:'decision',observationId:stale?'stale':frame.observationId,value:answers.shift()}:{schemaVersion:3,kind:'acknowledgement'};
    let text=JSON.stringify(result);if(frame.kind===duplicateKind)text=text.replace(/}$/,',"value":true,"val\\u0075e":false}');
    return {status:200,body:text};
  }};
  const js=source.replace(/^import .*;$/gm,'').replace('export const options=','const options=').replace('export default async function(){','async function run(){')+'\n({run,options})';
  const runtime=runInNewContext(js,{
    __ENV:{MINIPERF_RUNTIME_PROTOCOL:protocol,MINIPERF_RUNTIME_PORT:'3456',MINIPERF_RUNTIME_TOKEN:'token'},
    Date:class extends Date {static now(){if(jumpOnTerminal&&frames.at(-1)?.kind==='acknowledgement'&&new Error().stack.includes('at frame'))now=1e6;return now;}},setTimeout,clearTimeout,open:()=> '[]',browser:{newPage:async()=>page},http,crypto:{randomBytes},
    encoding:{b64encode:value=>Buffer.from(value).toString('base64')},
    Counter:class {add(value){counts.push(value)}},sleep:()=>{},
    execution:{test:{abort(reason){throw Error(reason);}}},
  });
  return {source,runtime,effects,frames,counts,timeouts};
}

test('reviewed program selects only its false arm and sends host capture handles',async()=>{
  const {source,runtime,effects,frames,counts}=harness();
  assert.equal(spawnSync(process.execPath,['--input-type=module','--check'],{input:source}).status,0);
  assert.ok(source.indexOf("frame('handshake'")<source.indexOf('browser.newPage('));
  await runtime.run();
  assert.deepEqual(effects,[origin+'/','#wait']);
  assert.deepEqual(frames.map(frame=>frame.kind),['handshake','visit-start','observation','acknowledgement','terminal']);
  assert.equal(frames[1].user,2);assert.equal(frames[1].iteration,3);
  assert.deepEqual(frames[2].evidence,{kind:'capture'});
  assert.deepEqual(frames[4].skippedSlots,['then']);
  assert.deepEqual(counts,[0,1]);
  assert.equal(runtime.options.thresholds.miniperf_control_completed[0],'count==1');
});

test('stale decision emits failure without dispatching a branch',async()=>{
  const {runtime,effects,frames,counts}=harness({stale:true});
  await assert.rejects(runtime.run(),/RUNTIME_AI_DECISION_INVALID/);
  assert.deepEqual(effects,[origin+'/']);
  assert.deepEqual(frames.map(frame=>frame.kind),['handshake','visit-start','observation','terminal']);
  assert.equal(frames.at(-1).outcome,'operational_failure');
  // Only a failure of the browser itself is named in the receipt.
  assert.equal(Object.hasOwn(frames.at(-1),'reasonCode'),false);
  assert.deepEqual(counts,[0]);
});

test('invalid reviewed identity and origin are refused',()=>{
  assert.throws(()=>k6BrowserRuntimePlugin(steps,'file:///','function(){}'));
  assert.throws(()=>k6BrowserRuntimePlugin(steps,origin,'function(){}',{user:0}));
  assert.throws(()=>k6BrowserRuntimePlugin(steps,origin,'function(){}',{},'unknown'));
});

test('bounded visits preserve attempt counts, loop counts and saved labels',async()=>{
  const node=(id,kind,extra={})=>({id,path:'steps.'+id,kind,...extra});
  const program=[{kind:'go',url:origin+'/'},
    {kind:'waitFor',node:node('wait','waitFor',{maxAttempts:2,timeoutMs:10000,intervalMs:1}),steps:[]},
    {kind:'while',node:node('loop','while',{maxAttempts:2,timeoutMs:10000,intervalMs:1}),bodySlot:'steps',steps:[{kind:'click',selector:'#work'}]},
    {kind:'until',node:node('until','until',{maxAttempts:2,timeoutMs:10000,intervalMs:1}),bodySlot:'steps',steps:[{kind:'click',selector:'#work'}]},
    {kind:'decide',node:node('status','decide',{labels:['ready','pending'],destination:'status'})},
    {kind:'ifValue',variable:'status',equals:'ready',then:[{kind:'click',selector:'#buy'}],else:[{kind:'click',selector:'#wait'}]},
  ];
  const {runtime,effects,frames}=harness({program,replies:[false,true,true,false,false,true,'ready']});
  await runtime.run();
  assert.deepEqual(effects,[origin+'/','#work','#work','#work','#buy']);
  assert.deepEqual(frames.filter(frame=>frame.kind==='observation').map(frame=>frame.attempt),[1,2,1,2,1,2,1]);
  assert.deepEqual(frames.filter(frame=>frame.kind==='terminal').map(frame=>frame.bodyCount),[0,1,2,0]);
});

test('a failed entered body is counted and never reported as a skip',async()=>{
  const program=[{kind:'go',url:origin+'/'},{kind:'while',node:{id:'loop',path:'steps[1]',maxAttempts:2,timeoutMs:10000,intervalMs:1},bodySlot:'steps',steps:[{kind:'click',selector:'#fail'}]}];
  const {runtime,frames}=harness({program,replies:[true],failSelector:'#fail'});
  await assert.rejects(runtime.run(),/RUNTIME_AI_BROWSER_FAILED/);
  const terminal=frames.at(-1);
  assert.equal(terminal.outcome,'operational_failure');
  assert.equal(terminal.reasonCode,'RUNTIME_AI_BROWSER_FAILED');
  assert.equal(terminal.bodyCount,1);
  assert.deepEqual(terminal.skippedSlots,[]);
});

test('changed pixels fail with a stale observation reference and withhold both actions',async()=>{
  const {runtime,effects,frames}=harness({changed:true});
  await assert.rejects(runtime.run(),/RUNTIME_AI_TARGET_CHANGED/);
  assert.deepEqual(effects,[origin+'/']);
  assert.deepEqual(frames.map(f=>f.kind),['handshake','visit-start','observation','terminal']);
  assert.equal(frames.at(-1).staleObservationId,frames[2].observationId);
  assert.deepEqual(frames.at(-1).skippedSlots,['then','else']);
});


test('requires explicit v3 before host or browser use',()=>{
  for(const protocol of [undefined,'','1','2','invalid'])assert.throws(()=>harness({protocol:protocol===undefined?null:protocol}),/Invalid runtime protocol/);
});
test('rejects duplicate decoded decision keys before acknowledging or acting',async()=>{
  const {runtime,effects,frames}=harness({duplicateKind:'observation'});
  await assert.rejects(runtime.run());
  assert.deepEqual(effects,[origin+'/']);
  assert.equal(frames.some(f=>f.kind==='acknowledgement'),false);
  assert.deepEqual(frames.at(-1).skippedSlots,['then','else']);
});
test('failed selected arm retains the unentered arm',async()=>{
  const {runtime,frames}=harness({failSelector:'#wait'});
  await assert.rejects(runtime.run());
  assert.deepEqual(frames.at(-1).skippedSlots,['then']);
});
test('lost terminal acknowledgement does not send a second terminal',async()=>{
  const {runtime,frames}=harness({lostTerminal:true});
  await assert.rejects(runtime.run());
  assert.equal(frames.filter(f=>f.kind==='terminal').length,1);
});

test('expired origin check prevents the next click',async()=>{
 const program=[{kind:'go',url:origin+'/'},{kind:'until',node:{id:'loop',path:'steps[1]',maxAttempts:1,timeoutMs:10,intervalMs:1},bodySlot:'steps',steps:[{kind:'click',selector:'#work'}]}];
 const {runtime,effects}=harness({program,slowOrigin:true});
 await assert.rejects(runtime.run(),/RUNTIME_AI_TIMEOUT/);
 assert.deepEqual(effects,[origin+'/']);
});
test('failed switch retains unselected cases',async()=>{
 const program=[{kind:'go',url:origin+'/'},{kind:'switch',node:{id:'switch',path:'steps[1]',labels:['a','b']},cases:{a:[{kind:'click',selector:'#fail'}],b:[]}}];
 const {runtime,frames}=harness({program,replies:['a'],failSelector:'#fail'});
 await assert.rejects(runtime.run());assert.deepEqual(frames.at(-1).skippedSlots,['cases.b']);
});

test('late target is bounded by the remaining deadline',async()=>{
 const program=[{kind:'until',node:{id:'loop',path:'steps[0]',maxAttempts:1,timeoutMs:10,intervalMs:1},bodySlot:'steps',steps:[{kind:'click',selector:'#work'}]}];
 const {runtime,effects}=harness({program,slowTarget:true});await assert.rejects(runtime.run(),/RUNTIME_AI_TIMEOUT/);assert.deepEqual(effects,[]);
});
test('duplicate acknowledgement fields abort before entering a visit',async()=>{
 const {runtime,effects,frames}=harness({duplicateKind:'handshake'});await assert.rejects(runtime.run());assert.deepEqual(effects,[]);assert.equal(frames.length,1);
});
test('failed observation retains an unentered loop body',async()=>{
 const program=[{kind:'while',node:{id:'loop',path:'steps[0]',maxAttempts:1,timeoutMs:10,intervalMs:1},bodySlot:'steps',steps:[]}];
 const {runtime,frames}=harness({program,stale:true});await assert.rejects(runtime.run());assert.deepEqual(frames.at(-1).skippedSlots,['steps']);
});

test('explicit browser channel is bound to the launcher environment',()=>{
  for(const browser of ['chrome','chromium']){
    const source=k6BrowserRuntimePlugin(steps,origin,'function snapshot(){}',{browser});
    assert.ok(source.includes('__ENV.MINIPERF_RUNTIME_BROWSER!=="'+browser+'"'));
  }
  assert.throws(()=>k6BrowserRuntimePlugin(steps,origin,'function snapshot(){}',{browser:'unknown'}),/Unsupported reviewed browser/);
});

test('only completed final attempts carry the exhaustion marker',async()=>{
  for (const kind of ['while','until','waitFor']) {
    for (const failed of kind==='waitFor' ? [false] : [false,true]) {
      const node={id:'poll',path:'steps[1]',maxAttempts:1,timeoutMs:1000,intervalMs:1};
      const program=[{kind:'go',url:origin+'/'},{kind,node,bodySlot:'steps',steps:[{kind:'click',selector:'#work'}]}];
      const {runtime,frames,effects}=harness({program,replies:[kind==='while'],failSelector:failed?'#work':undefined});
      await assert.rejects(runtime.run(),failed ? /RUNTIME_AI_BROWSER_FAILED/ : /RUNTIME_AI_ATTEMPTS_EXHAUSTED/);
      const terminal=frames.at(-1);
      assert.equal(terminal.kind,'terminal');
      assert.equal(terminal.outcome,'operational_failure');
      assert.equal(terminal.bodyCount,kind==='waitFor'?0:1);
      assert.deepEqual(effects,kind==='waitFor'||failed?[origin+'/']:[origin+'/','#work']);
      if (failed) assert.equal(Object.hasOwn(terminal,'exhausted'),false);
      else assert.equal(terminal.exhausted,true);
    }
  }
});

test('navigation checks survive a document context change after a click',async()=>{
  for(const [url,allowed] of [[origin+'/next',true],['https://other.example/next',false]]){
    const program=[{kind:'go',url:origin+'/'},{kind:'click',selector:'#next'},{kind:'click',selector:'#continue'}];
    const {runtime,effects}=harness({program,detachedAfterClick:true,afterClickUrl:url});
    if(allowed)await runtime.run();else await assert.rejects(runtime.run());
    assert.deepEqual(effects,[origin+'/','#next',...(allowed?['#continue']:[])]);
  }
});

test('readiness failure and deadline leave the dispatched click counted once',async()=>{
  for(const [failure,reason] of [['Page closed',/RUNTIME_AI_BROWSER_FAILED/],['deadline',/RUNTIME_AI_TIMEOUT/]]){
    const program=[{kind:'go',url:origin+'/'},{kind:'click',selector:'#first'},{kind:'click',selector:'#second'}];
    const {runtime,effects}=harness({program,readinessFailure:failure});
    await assert.rejects(runtime.run(),reason);
    assert.deepEqual(effects,[origin+'/','#first']);
  }
});

test('a refused visit-start still reports a failure receipt with every skipped slot',async()=>{
  const {runtime,effects,frames}=harness({refuseKind:'visit-start'});
  await assert.rejects(runtime.run());
  assert.deepEqual(effects,[origin+'/']);
  assert.deepEqual(frames.map(f=>f.kind),['handshake','visit-start','terminal']);
  const terminal=frames.at(-1);
  assert.equal(terminal.outcome,'operational_failure');
  assert.equal(terminal.observationId,null);
  assert.deepEqual(terminal.skippedSlots,['then','else']);
});

test('a passed receipt that expired before dispatch is replaced by a failure receipt',async()=>{
  const program=[{kind:'go',url:origin+'/'},{kind:'waitFor',node:{id:'wait',path:'steps[1]',maxAttempts:1,timeoutMs:10000,intervalMs:1},steps:[]}];
  const {runtime,frames}=harness({program,replies:[true],jumpOnTerminal:true});
  await assert.rejects(runtime.run(),/RUNTIME_AI_TIMEOUT/);
  const terminals=frames.filter(f=>f.kind==='terminal');
  assert.equal(terminals.length,1);
  assert.equal(terminals[0].outcome,'operational_failure');
});

test('a transport that gives up at the visit deadline reports a timeout, not a refusal',async()=>{
  const program=[{kind:'go',url:origin+'/'},{kind:'waitFor',node:{id:'wait',path:'steps[1]',maxAttempts:2,timeoutMs:2000,intervalMs:5000},steps:[]}];
  const {runtime,frames}=harness({program,timeoutKind:'observation'});
  await assert.rejects(runtime.run(),/RUNTIME_AI_TIMEOUT/);
  assert.equal(frames.filter(f=>f.kind==='terminal').length,1);
});

test("a visit's budget starts when the host accepts visit-start",async()=>{
  const program=[{kind:'go',url:origin+'/'},{kind:'waitFor',node:{id:'wait',path:'steps[1]',maxAttempts:1,timeoutMs:1000,intervalMs:1},steps:[]}];
  const {runtime,timeouts}=harness({program,replies:[true],startDelay:600});
  await runtime.run();
  assert.equal(timeouts.find(([kind])=>kind==='observation')[1],'1000ms');
});
