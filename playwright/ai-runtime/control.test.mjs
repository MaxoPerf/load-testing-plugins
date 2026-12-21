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

test('shared walker retains saved step values and reports unentered while body on observation failure', async()=>{
  const source=nodeControlPlugin();
  const walker=source.slice(source.indexOf('async function runControls'));
  const frames=[];
  const frame=async(kind,fields)=>{frames.push({kind,...fields});return {value:false};};
  const journey=async name=>name==='conditions.js'?{condition:()=>scope=>scope.step.paid===false}:
    {assign:(scope,key,value)=>{scope.step[key.split('.').at(-1)]=value;}};
  const create=new Function('journey','frame','stop','randomUUID','delay',walker+';return runControls');
  const run=create(journey,frame,new AbortController(),()=> 'visit',async()=>{});
  const actions=[];
  await run([{kind:'decide',node:{id:'d',path:'x',destination:'step.paid'}},
    {kind:'ifValue',condition:'test',then:[{kind:'chosen'}],else:[]}],{
    observe:async(_node,send,confirm)=>{const reply=await send({observationId:'o',mode:'decide'});await confirm('o',reply.value);return reply.value;},
    action:async row=>actions.push(row.kind),
  });
  assert.deepEqual(actions,['chosen']);
  frames.length=0;
  await assert.rejects(run([{kind:'while',bodySlot:'do',steps:[],node:{id:'w',path:'w'}}],{
    observe:async()=>{throw Error('observation failed');},action:async()=>{},
  }),/observation failed/);
  assert.deepEqual(frames.at(-1).skippedSlots,['do']);
});

test('browser selection launches the requested channel',()=>{
  const chrome=playwrightRuntimePlugin(steps,{...options,browser:'chrome'});
  const chromium=playwrightRuntimePlugin(steps,{...options,browser:'chromium'});
  assert.match(chrome,/channel:"chrome"/);
  assert.match(chromium,/channel:"chromium"/);
  assert.doesNotMatch(chromium,/MINIPERF_TEST_CHROME/);
  assert.throws(()=>playwrightRuntimePlugin(steps,{...options,browser:'unknown'}),/Unsupported reviewed browser/);
});

test('bounded bodies expose their current loop and restore the outer loop after each visit',async()=>{
  const answers=[true,false,false,true],seen=[];
  const frame=async kind=>kind==='observation'?{value:answers.shift()}:{};
  const source=nodeControlPlugin();
  const walker=source.slice(source.indexOf('async function runControls'));
  const run=new Function('journey','frame','stop','randomUUID','delay',walker+';return runControls')(
    async()=>({}),frame,new AbortController(),()=> 'visit',async()=>{});
  const action={kind:'record'};
  await run([{kind:'repeat',count:1,steps:[
    ...['while','until'].map(kind=>({kind,bodySlot:'do',steps:[action],node:{id:kind,path:kind,maxAttempts:2,timeoutMs:1000,intervalMs:1}})),action]}],{
    async observe(_node,send,confirm){
      const reply=await send({observationId:'o',mode:'decide'});
      await confirm('o',reply.value);
      return reply.value;
    },
    async action(_row,{loop}){
      seen.push([loop.index,loop.number,loop.count,loop.first,loop.last,loop.parent?.number]);
    },
  });
  assert.deepEqual(seen,[[0,1,2,true,false,1],[0,1,2,true,false,1],[1,2,2,false,true,1],[0,1,1,true,true,undefined]]);
});

test('host capture negotiates before attaching and sends a capture reference',async()=>{
  const script=playwrightRuntimePlugin(steps,{...options,hostCapture:true});
  assert.equal(spawnSync(process.execPath,['--input-type=module','--check'],{input:script}).status,0);
  assert.ok(script.indexOf("await frame('handshake'")<script.indexOf('await chromium.connectOverCDP('));
  assert.doesNotMatch(script,/chromium\.launch\(/);
  const source=nodeControlPlugin(true);
  const walker=source.slice(source.indexOf('async function runControls'));
  const frames=[];
  const frame=async(kind,data)=>{frames.push({kind,...data});return {value:true};};
  const run=new Function('journey','frame','stop','randomUUID','delay',walker+';return runControls')(
    async()=>({}),frame,new AbortController(),()=> 'visit',async()=>{});
  await run([{kind:'if',node:{id:'d',path:'x',children:['then']},then:[],else:[],hasElse:false}],{
    async observe(_node,send,confirm){
      const reply=await send({mode:'decide',observationId:'sample',pngBase64:'driver-pixels'});
      await confirm('sample',reply.value);
      return reply.value;
    },
  });
  assert.deepEqual(frames.find(f=>f.kind==='observation').evidence,{kind:'capture'});
});

function walker(frame,stop=new AbortController()){
  const source=nodeControlPlugin();
  return new Function('journey','frame','stop','randomUUID','delay',source.slice(source.indexOf('async function runControls'))+';return runControls')(
    async()=>({}),frame,stop,()=> 'visit',async()=>{});
}
const branch=[{kind:'if',node:{id:'d',path:'x',children:['then','else']},then:[],else:[],hasElse:true}];
const driver={observe:async(_node,send,confirm)=>{const reply=await send({observationId:'o',mode:'decide'});await confirm('o',reply.value);return reply.value;}};

test('a refused visit-start still reports a failure receipt with every skipped slot',async()=>{
  const frames=[];
  const frame=async(kind,fields)=>{frames.push({kind,...fields});if(kind==='visit-start')throw Error('Runtime host rejected visit-start');return {value:true};};
  await assert.rejects(walker(frame)(branch,driver),/rejected visit-start/);
  assert.deepEqual(frames.map(f=>f.kind),['visit-start','terminal']);
  assert.equal(frames[1].outcome,'operational_failure');
  assert.deepEqual(frames[1].skippedSlots,['then','else']);
});

test('a passed receipt that never left this worker is replaced, a lost one is not repeated',async()=>{
  for(const unsent of [true,false]){
    const frames=[];
    const frame=async(kind,fields)=>{
      frames.push({kind,...fields});
      if(kind==='terminal'&&fields.outcome==='passed'){const error=Error('RUNTIME_AI_TIMEOUT');error.unsent=unsent;throw error;}
      return {value:true};
    };
    await assert.rejects(walker(frame)(branch,driver));
    assert.deepEqual(frames.filter(f=>f.kind==='terminal').map(f=>f.outcome),unsent?['passed','operational_failure']:['passed']);
  }
});

test('the worker requires explicit protocol 3 before contacting the host',()=>{
  const source=nodeControlPlugin();
  assert.ok(source.indexOf("protocol!=='3'")>=0&&source.indexOf("protocol!=='3'")<source.indexOf("await frame('handshake'"));
});

test('a late refusal after the visit deadline is reported as a timeout',async()=>{
  const frames=[];
  const frame=async(kind,fields)=>{frames.push({kind,...fields});if(kind==='observation'){throw Error('Runtime host rejected observation');}return {value:true};};
  const wait=[{kind:'waitFor',node:{id:'w',path:'x',timeoutMs:10,maxAttempts:1,intervalMs:1},steps:[]}];
  await assert.rejects(walker(frame)(wait,{observe:async(_n,send)=>(await send({observationId:'o',mode:'decide'})).value}),/RUNTIME_AI_TIMEOUT/);
  assert.equal(frames.at(-1).kind,'terminal');
});

test('a cancelled visit still sends its terminal receipt after the stop signal fired',async()=>{
  const frames=[];
  const stop=new AbortController();
  const frame=async(kind,fields,signal)=>{
    frames.push({kind,signal,...fields});
    if(kind==='observation'){stop.abort();throw Error('RUNTIME_AI_CANCELLED');}
    return {value:true};
  };
  const wait=[{kind:'waitFor',node:{id:'w',path:'x',maxAttempts:1,intervalMs:1},steps:[]}];
  await assert.rejects(walker(frame,stop)(wait,{observe:async(_n,send)=>(await send({observationId:'o',mode:'decide'})).value}),/RUNTIME_AI_CANCELLED/);
  const terminal=frames.at(-1);
  assert.equal(terminal.kind,'terminal');
  assert.equal(terminal.outcome,'cancelled');
  assert.equal(terminal.signal.aborted,false);
});

test('a popup navigation request issued before its frame exists is aborted and flags the target as changed',async()=>{
  const script=playwrightRuntimePlugin(steps,options);
  const start=script.indexOf("await context.route('**/*',"),end=script.indexOf('\n  });',start)+6;
  const AsyncFunction=Object.getPrototypeOf(async()=>{}).constructor;
  const install=new AsyncFunction('context','tabs',`let unexpected=false;${script.slice(start,end)}return ()=>unexpected;`);
  const run=async frame=>{
    let handler;const seen=[];
    const flag=await install({route:async(_glob,fn)=>{handler=fn;}},['tab']);
    const route={request:()=>({isNavigationRequest:()=>true,frame}),abort:async()=>seen.push('abort'),continue:async()=>seen.push('continue')};
    await handler(route);
    return {seen,unexpected:flag()};
  };
  const unavailable=()=>{throw Error('Frame for this navigation request is not available, because the request was issued before the frame is created.');};
  assert.deepEqual(await run(unavailable),{seen:['abort'],unexpected:true});
  assert.deepEqual(await run(()=>({page:()=>'popup'})),{seen:['abort'],unexpected:true});
  assert.deepEqual(await run(()=>({page:()=>'tab'})),{seen:['continue'],unexpected:false});
});
