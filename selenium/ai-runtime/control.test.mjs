import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {seleniumRuntimePlugin} from './plugin.ts';
import {nodeControlPlugin} from '../../playwright/ai-runtime/plugin.ts';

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
