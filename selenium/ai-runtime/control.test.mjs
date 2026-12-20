import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {seleniumRuntimePlugin} from './plugin.ts';
import {nodeControlPlugin,playwrightRuntimePlugin} from '../../playwright/ai-runtime/plugin.ts';

const options={origin:'https://shop.example',runtimeModule:'./journey/browser-control-selenium.js'};
const steps=[{kind:'go',url:options.origin+'/'},{kind:'waitFor',
  node:{id:'stock',path:'steps[1]',maxAttempts:2,timeoutMs:10000,intervalMs:1000},steps:[]}];

test('the Selenium export negotiates v3 before starting WebDriver and closes it on failure',()=>{
  const shared=nodeControlPlugin();
  const script=seleniumRuntimePlugin(steps,options,shared);
  assert.equal(script,seleniumRuntimePlugin(steps,options,shared));
  assert.ok(script.includes(shared));
  assert.ok(script.indexOf("await frame('handshake'")>=0);
  assert.ok(script.indexOf("await frame('handshake'")<script.indexOf('await startSeleniumDriver('));
  assert.match(script,/finally\s*\{\s*await driver.close\(\)/);
  assert.doesNotMatch(script,/chromium\.launch|playwright-core/);
  for(const key of ['user','iteration']){
    for(const n of [0,-1,'1',1.25,Infinity]){
      assert.throws(()=>seleniumRuntimePlugin(steps,{...options,[key]:n},shared));
    }
  }
  const check=spawnSync(process.execPath,['--input-type=module','--check'],{input:script,timeout:10000});
  assert.equal(check.status,0,String(check.stderr));
  for(const origin of ['file:///','https://shop.example/path','https://u@shop.example']){
    assert.throws(()=>seleniumRuntimePlugin(steps,{...options,origin},shared));
  }
});

test('reviewed browser selection reaches WebDriver startup',()=>{
  for(const browser of ['chrome','chromium']){
    const script=seleniumRuntimePlugin(steps,{...options,browser},nodeControlPlugin());
    assert.ok(script.includes('secrets,stop.signal,"'+browser+'")'));
  }
  assert.throws(()=>seleniumRuntimePlugin(steps,{...options,browser:'unknown'},''),/Unsupported reviewed browser/);
});

for (const [driver, generate] of [
  ['Selenium', rows => seleniumRuntimePlugin(rows, options, nodeControlPlugin())],
  ['Playwright', rows => playwrightRuntimePlugin(rows, {...options, playwrightModule:'playwright-core'})],
]) {
  test(driver+' reports exhaustion only after the final check and required actions finish', async () => {
    for (const kind of ['while', 'until', 'waitFor']) {
      for (const failAction of kind==='waitFor' ? [false] : [false, true]) {
        const node={id:'poll', path:'steps[0]', maxAttempts:2, timeoutMs:5000, intervalMs:1};
        const rows=[{kind, node, bodySlot:'do', steps:[{kind:'click'}]}];
        const script=generate(rows);
        const walker=script.slice(script.indexOf('async function runControls'),
          script.indexOf(driver==='Selenium'?'const driver=await':'const {chromium}=playwright'));
        const frames=[];
        const frame=async (type,fields) => {
          frames.push({type,...fields});
          return {value:kind==='while'};
        };
        const run=new Function('journey','frame','stop','randomUUID','delay',
          walker+';return runControls')(
          async()=>({}),frame,new AbortController(),()=> 'visit',async()=>{});
        let actions=0;
        await assert.rejects(run(rows,{
          async observe(_node,send,confirm) {
            const reply=await send({observationId:'o',mode:'decide'});
            await confirm('o',reply.value);
            return reply.value;
          },
          async action() {
            if (++actions===2 && failAction) throw Error('final action failed');
          },
        }),failAction ? /final action failed/ : /RUNTIME_AI_ATTEMPTS_EXHAUSTED/);
        const terminal=frames.at(-1);
        assert.equal(terminal.type,'terminal');
        assert.equal(terminal.outcome,'operational_failure');
        assert.equal(terminal.bodyCount,kind==='waitFor'?0:2);
        if (failAction) assert.equal(Object.hasOwn(terminal,'exhausted'),false);
        else assert.equal(terminal.exhausted,true);
      }
    }
  });
}
