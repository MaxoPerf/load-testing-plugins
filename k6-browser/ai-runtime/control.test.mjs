import {test} from 'node:test';
import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {runInNewContext} from 'node:vm';
import {spawnSync} from 'node:child_process';
import {k6BrowserRuntimePlugin} from './plugin.ts';

const origin='https://shop.example';
const steps=[{kind:'go',url:origin+'/'},{kind:'if',node:{id:'stock',path:'steps[1]'},hasElse:true,
  then:[{kind:'click',selector:'#buy'}],else:[{kind:'click',selector:'#wait'}]}];

function harness({changed=false,stale=false,mode,program=steps,replies=[false],failSelector}={}) {
  const source=k6BrowserRuntimePlugin(program,origin,'function snapshot(){}',{user:2,iteration:3},mode);
  const answers=[...replies];
  const effects=[],frames=[],counts=[];
  const page={
    context:()=>({pages:()=>[page],close:async()=>{}}),
    goto:async url=>effects.push(url),
    locator:selector=>({click:async()=>{if(selector===failSelector)throw Error('fixture action failed');effects.push(selector);}}),
    evaluate:async fn=>{
      const code=String(fn);
      if(code.includes('location.origin'))return origin;
      if(code.includes('querySelectorAll'))return {metadata:{viewport:{width:800,height:600},elements:[],masks:[]},destinations:[],ids:[]};
    },
    screenshot:async()=>{const image=new Uint8Array(24);if(changed&&frames.some(f=>f.kind==="observation"))image[0]=1;image[18]=3;image[19]=32;image[22]=2;image[23]=88;return image.buffer;},
  };
  const http={post(url,body,options){
    assert.equal(url,'http://127.0.0.1:3456/v3/control');
    assert.equal(options.headers.authorization,'Bearer token');
    assert.equal(options.tags.miniperf_internal,'runtime');
    const frame=JSON.parse(body);frames.push(frame);
    const result=frame.kind==='observation'?{schemaVersion:3,kind:'decision',observationId:stale?'stale':frame.observationId,value:answers.shift()}:{schemaVersion:3,kind:'acknowledgement'};
    return {status:200,body:JSON.stringify(result)};
  }};
  const js=source.replace(/^import .*;$/gm,'').replace('export const options=','const options=').replace('export default async function(){','async function run(){')+'\n({run,options})';
  const runtime=runInNewContext(js,{
    __ENV:{MINIPERF_RUNTIME_PORT:'3456',MINIPERF_RUNTIME_TOKEN:'token'},
    open:()=> '[]',browser:{newPage:async()=>page},http,crypto:{randomBytes},
    encoding:{b64encode:value=>Buffer.from(value).toString('base64')},
    Counter:class {add(value){counts.push(value)}},sleep:()=>{},
    execution:{test:{abort(reason){throw Error(reason);}}},
  });
  return {source,runtime,effects,frames,counts};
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
