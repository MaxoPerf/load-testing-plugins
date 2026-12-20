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
