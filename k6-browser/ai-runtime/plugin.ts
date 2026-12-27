/** Emit the native k6 browser runtime from an already reviewed control tree. */
export function k6BrowserRuntimePlugin(program:unknown[],origin:string,snapshotSource:string,identity:{user?:number;iteration?:number;browser?:'chrome'|'chromium'}={},captureMode:'host'|'page'='host'):string {
  const reviewed=new URL(origin);
  if(!Array.isArray(program)||!['http:','https:'].includes(reviewed.protocol)||reviewed.origin!==origin||reviewed.username||reviewed.password||typeof snapshotSource!=='string'||!snapshotSource||snapshotSource.length>65536)throw Error('Invalid reviewed browser program');
  if(identity.browser!==undefined&&!['chrome','chromium'].includes(identity.browser))throw Error('Unsupported reviewed browser');
  const user=identity.user??1, iteration=identity.iteration??1;
  if(!Number.isSafeInteger(user)||user<1||!Number.isSafeInteger(iteration)||iteration<1)throw Error('Invalid browser control identity');
  if(captureMode!=='host'&&captureMode!=='page')throw Error('Invalid browser capture mode');
  return `import { browser } from 'k6/browser';
import http from 'k6/http';
import encoding from 'k6/encoding';
import crypto from 'k6/crypto';
import { sleep } from 'k6';
import execution from 'k6/execution';
import { Counter } from 'k6/metrics';
const steps=${JSON.stringify(program)},origin=${JSON.stringify(origin)},source=${JSON.stringify(snapshotSource)},user=${user},iteration=${iteration},captureMode=${JSON.stringify(captureMode)};
const mask='input,textarea,select,[contenteditable],iframe,frame,object,embed,[data-runtime-ai-redact],[aria-hidden=true]';
${identity.browser?`if(__ENV.MINIPERF_RUNTIME_BROWSER!==${JSON.stringify(identity.browser)})throw Error('Unexpected browser channel');`:''}
if(__ENV.MINIPERF_RUNTIME_PROTOCOL!=='3')throw Error('Invalid runtime protocol');
if(!/^[1-9][0-9]{0,4}$/.test(__ENV.MINIPERF_RUNTIME_PORT||'')||Number(__ENV.MINIPERF_RUNTIME_PORT)>65535||!__ENV.MINIPERF_RUNTIME_TOKEN)throw Error('Invalid runtime host');
let secretText;try{secretText=open('/proc/self/fd/3');}catch{throw Error('Secret descriptor unavailable');}
let secrets;try{secrets=JSON.parse(secretText);}catch{throw Error('Invalid secret input');}
if(!Array.isArray(secrets)||!secrets.every(value=>typeof value==='string'))throw Error('Invalid secret input');
if(secrets.some(value=>value.length>0))throw Error('RUNTIME_AI_EVIDENCE_UNAVAILABLE');
const endpoint='http://127.0.0.1:'+__ENV.MINIPERF_RUNTIME_PORT+'/v3/control';
const controlCompleted=new Counter('miniperf_control_completed');
export const options={thresholds:{miniperf_control_completed:['count==1']},scenarios:{browser:{executor:'per-vu-iterations',vus:1,iterations:1,options:{browser:{type:'chromium'}}}}};
const stable=value=>value===null||typeof value!=='object'?JSON.stringify(value):Array.isArray(value)?'['+value.map(stable).join(',')+']':'{'+Object.keys(value).sort().map(key=>JSON.stringify(key)+':'+stable(value[key])).join(',')+'}';
const uuid=()=>{const bytes=new Uint8Array(crypto.randomBytes(16));bytes[6]=(bytes[6]&15)|64;bytes[8]=(bytes[8]&63)|128;const value=Array.from(bytes,v=>v.toString(16).padStart(2,'0')).join('');return value.slice(0,8)+'-'+value.slice(8,12)+'-'+value.slice(12,16)+'-'+value.slice(16,20)+'-'+value.slice(20);};
function frame(kind,fields,deadline=Infinity){
 const remaining=deadline-Date.now();if(remaining<=0){const late=Error('RUNTIME_AI_TIMEOUT');late.unsent=true;throw late;}
 const response=http.post(endpoint,JSON.stringify({schemaVersion:3,kind,...fields}),{headers:{'content-type':'application/json',authorization:'Bearer '+__ENV.MINIPERF_RUNTIME_TOKEN},redirects:0,timeout:Math.max(1,Math.min(20000,remaining))+'ms',tags:{name:'__miniperf_runtime',miniperf_internal:'runtime'}});
 if(response.status!==200){
  // The transport gave up at this visit's deadline, so report the deadline rather than a refusal.
  if(response.status===0&&Number.isFinite(deadline)&&deadline-Date.now()<=50)throw Error('RUNTIME_AI_TIMEOUT');
  throw Error('Runtime host rejected '+kind);
 }
 if(typeof response.body!=='string'||response.body.length>16384)throw Error('Invalid runtime host response');
 let result;try{
  const stack=[];const tokens=response.body.match(/"(?:\\\\.|[^"\\\\])*"|[{}\\[\\]:,]/g)||[];
  for(let i=0;i<tokens.length;i++){const t=tokens[i];if(t==='{')stack.push(new Set());else if(t==='[')stack.push(null);else if(t==='}'||t===']')stack.pop();else if(t[0]==='"'&&tokens[i+1]===':'){const key=JSON.parse(t),keys=stack[stack.length-1];if(!keys||keys.has(key))throw Error('duplicate key');keys.add(key);}}
  result=JSON.parse(response.body);}catch{throw Error('Invalid runtime host response');}
 if(!result||result.schemaVersion!==3||(kind==='observation'?result.kind!=='decision':result.kind!=='acknowledgement'||Object.keys(result).length!==2))throw Error('Invalid runtime host response');
 return result;
}
export default async function(){
 controlCompleted.add(0);
 const code=error=>typeof error?.message==='string'&&/^RUNTIME_AI_[A-Z_]+$/.test(error.message)?error.message:'RUNTIME_AI_BROWSER_FAILED';
 const frameCodes=['RUNTIME_AI_BROWSER_FAILED','RUNTIME_AI_PAGE_SNAPSHOT_FAILED','RUNTIME_AI_MASK_OVERLAY_FAILED','RUNTIME_AI_SCREENSHOT_FAILED'];
 try {
 frame('handshake',{capability:'aiControlV1'});
 const page=await browser.newPage({viewport:{width:800,height:600}});
 try{
  const read=async()=>{try{return await page.evaluate(({source,mask})=>{
   if(Array.from(document.querySelectorAll('*')).some(e=>e.shadowRoot!==null||e.localName.includes('-'))||document.querySelector(':modal,:popover-open'))throw Error('Unsupported page content');
   const result=(0,eval)('('+source+')')({maskSelector:mask,maxBytes:10240,secrets:[]});
   const key=Symbol.for('miniperf.control.identities');
   const state=window[key]||(window[key]={ids:new WeakMap(),next:0});
   const ids=result.targets.map(node=>{if(!state.ids.has(node))state.ids.set(node,++state.next);return state.ids.get(node);});
   return {metadata:result.metadata,destinations:result.destinations,ids};
  },{source,mask});}catch{throw Error('RUNTIME_AI_PAGE_SNAPSHOT_FAILED');}};
  // The main frame's URL survives document replacement during link navigation.
  const checkOrigin=()=>{
   const pages=page.context()?.pages();
   if(!Array.isArray(pages)||pages.length!==1)throw Error('Unexpected browser window');
   if(!page.mainFrame().url().startsWith(origin+'/'))throw Error('Unexpected navigation');
  };
  async function click(selector,outerDeadline){
   checkOrigin();
   const deadline=Math.min(outerDeadline,Date.now()+30000);
   const remaining=()=>{const ms=deadline-Date.now();if(ms<=0)throw Error('RUNTIME_AI_TIMEOUT');return ms;};
   remaining();
   const key=uuid();
   await page.evaluate(key=>{
    const stop=new AbortController();
    const state={leaving:false,stop};
    const options={signal:stop.signal};
    navigation.addEventListener('navigate',e=>{state.leaving=!e.destination.sameDocument;},options);
    const stay=()=>{state.leaving=false;};
    navigation.addEventListener('navigateerror',stay,options);
    navigation.addEventListener('navigatesuccess',stay,options);
    window[key]=state;
   },key);
   // A click that waited out the visit deadline never dispatched, so it is a timeout, not a control failure.
   try{await page.locator(selector).click({timeout:remaining()});}
   catch(error){if(Date.now()>=deadline-20)throw Error('RUNTIME_AI_TIMEOUT');throw error;}
   // A click can stay on this document or replace it. Only inspect readiness
   // while Chrome swaps execution contexts; never dispatch input a second time.
   while(remaining()>0){
    try{
     if(await page.evaluate(key=>{
      const state=window[key];
      if(!state)return document.readyState==='complete';
      if(state.leaving)return false;
      state.stop.abort();delete window[key];return true;
     },key))break;
    }catch(error){
     if(!/Cannot find context with specified id|Execution context was destroyed/i.test(String(error)))throw error;
    }
    await new Promise(resolve=>setTimeout(resolve,Math.min(16,remaining())));
   }
   checkOrigin();remaining();
  }
  const capture=async()=>{
   checkOrigin();const before=await read();
   const maskId='miniperf-'+uuid();
   try{await page.evaluate(({mask,boxes,maskId})=>{
    const root=document.createElement('div');root.id=maskId;root.style.cssText='all:initial!important;position:fixed!important;inset:0!important;z-index:2147483647!important;pointer-events:none!important';
    const style=document.createElement('style');style.textContent=mask+'{transition:none!important;opacity:0!important;outline:none!important}';root.append(style);
    for(const [x,y,w,h] of boxes){if(w<=0||h<=0)continue;const box=document.createElement('div');box.style.cssText='all:initial!important;position:fixed!important;z-index:2147483647!important;pointer-events:none!important;background:#000!important;left:'+Math.floor(x-1)+'px!important;top:'+Math.floor(y-1)+'px!important;width:'+Math.ceil(w+2)+'px!important;height:'+Math.ceil(h+2)+'px!important';root.append(box);}
    document.documentElement.append(root);if(!style.sheet)throw Error('style blocked');
   },{mask,boxes:before.metadata.masks,maskId});}catch{throw Error('RUNTIME_AI_MASK_OVERLAY_FAILED');}
   let image;try{image=await page.screenshot({fullPage:false});}catch{throw Error('RUNTIME_AI_SCREENSHOT_FAILED');}finally{await page.evaluate(id=>document.getElementById(id)?.remove(),maskId);}
   checkOrigin();const after=await read();if(stable(before)!==stable(after))throw Error('RUNTIME_AI_TARGET_CHANGED');
   const bytes=new Uint8Array(image);const width=(bytes[16]*16777216+bytes[17]*65536+bytes[18]*256+bytes[19]),height=(bytes[20]*16777216+bytes[21]*65536+bytes[22]*256+bytes[23]);
   if(bytes.length>2097152||width!==before.metadata.viewport.width||height!==before.metadata.viewport.height)throw Error('RUNTIME_AI_EVIDENCE_UNAVAILABLE');
   return {snapshot:before,png:encoding.b64encode(image)};
  };
  const variables=Object.create(null);
  const run=async (rows,loop=[],outerDeadline=Infinity)=>{for(const row of rows){
   if(Date.now()>=outerDeadline)throw Error('RUNTIME_AI_TIMEOUT');
   if(row.kind==='ifValue'){
    if(!Object.prototype.hasOwnProperty.call(variables,row.variable))throw Error('Undefined decision value');
    const stored=variables[row.variable];
    if(row.equals===undefined?typeof stored!=='boolean':typeof stored!=='string')throw Error('Invalid decision value');
    await run(((row.equals===undefined?stored:stored===row.equals)?row.then:row.else)??[],loop,outerDeadline);
   }
   else if(row.kind==='go'){const remaining=outerDeadline-Date.now();if(remaining<=0)throw Error('RUNTIME_AI_TIMEOUT');await page.goto(row.url,Number.isFinite(remaining)?{timeout:Math.max(1,remaining)}:{});checkOrigin();if(Date.now()>=outerDeadline)throw Error('RUNTIME_AI_TIMEOUT');}
   else if(row.kind==='click')await click(row.selector,outerDeadline);
   else{
    if(row.kind==='decide')delete variables[row.node.destination];
    checkOrigin();const visitId=uuid();
    const bounded=['waitFor','while','until'].includes(row.kind);
    const budget=()=>Math.min(outerDeadline,Date.now()+(bounded?row.node.timeoutMs:20000));
    let deadline=budget();
    let observationId=null,bodyCount=0,terminal=false,staleObservationId;
    let exhausted=false;
    let skippedSlots=row.kind==='if'?(row.hasElse?['then','else']:['then']):row.kind==='switch'?row.node.labels.map(label=>'cases.'+label):['while','until'].includes(row.kind)?[row.bodySlot]:[];
    const changed=()=>{staleObservationId=observationId;throw Error('RUNTIME_AI_TARGET_CHANGED');};
    const check=()=>{if(Date.now()>=deadline)throw Error('RUNTIME_AI_TIMEOUT');};
    const observe=async attempt=>{
     check();const before=await capture();check();observationId=uuid();
     const evidence=captureMode==='host'?{kind:'capture'}:{schemaVersion:2,observationId,mode:'decide',viewport:before.snapshot.metadata.viewport,elements:before.snapshot.metadata.elements,pngBase64:before.png,maskBounds:before.snapshot.metadata.masks,...(row.node.labels?{labels:row.node.labels}:{})};
     const result=frame('observation',{visitId,observationId,attempt,evidence},deadline);
     if(Object.keys(result).length!==4||result.observationId!==observationId||(row.node.labels?typeof result.value!=='string'||!row.node.labels.includes(result.value):typeof result.value!=='boolean'))throw Error('RUNTIME_AI_DECISION_INVALID');
     check();const fresh=await capture();check();
     if(stable(before.snapshot)!==stable(fresh.snapshot)||before.png!==fresh.png)changed();
     frame('acknowledgement',{visitId,observationId},deadline);
     const after=await capture();check();
     if(stable(fresh.snapshot)!==stable(after.snapshot)||fresh.png!==after.png)changed();
     return result.value;
    };
    try{
     // A refused or lost visit-start still gets a failure receipt that lists every skipped slot.
     frame('visit-start',{visitId,nodeId:row.node.id,path:row.node.path,user,iteration,loop},outerDeadline);
     // The host starts this visit's clock when it accepts visit-start, so the budget starts there too.
     deadline=budget();
     let value;
     if(bounded){
      for(let attempt=1;attempt<=row.node.maxAttempts;attempt++){
       check();if(row.kind==='until'){bodyCount++;skippedSlots=[];await run(row.steps,loop.concat(attempt),deadline);check();}
       value=await observe(attempt);
       if(row.kind==='while'){
        if(!value)break;
        bodyCount++;skippedSlots=[];await run(row.steps,loop.concat(attempt),deadline);check();
       }else if(value)break;
       if(attempt===row.node.maxAttempts){
        exhausted=true;
        throw Error('RUNTIME_AI_ATTEMPTS_EXHAUSTED');
       }
       check();sleep(Math.min(row.node.intervalMs,Math.max(0,deadline-Date.now()))/1000);check();
      }
     }else{
      value=await observe(1);
      if(row.kind!=='decide'){
       const selected=row.kind==='if'?(value?'then':'else'):value;
       skippedSlots=row.kind==='if'?(value?(row.hasElse?['else']:[]):['then']):row.node.labels.filter(label=>label!==value).map(label=>'cases.'+label);
       await run(row.kind==='if'?row[selected]:row.cases[selected],loop,outerDeadline);
       if(Date.now()>=outerDeadline)throw Error('RUNTIME_AI_TIMEOUT');
      }
     }
     terminal=true;
     // A passed receipt that never left this worker is replaced by a failure receipt. A lost reply is not retried.
     try{frame('terminal',{visitId,observationId,outcome:'passed',bodyCount,skippedSlots},bounded?deadline:outerDeadline);}catch(error){if(error.unsent)terminal=false;throw error;}
     if(row.kind==='decide')variables[row.node.destination]=value;
    }catch(error){
     if(!terminal){
      terminal=true;frame('terminal',{visitId,observationId,staleObservationId,outcome:'operational_failure',bodyCount,skippedSlots,...(exhausted&&{exhausted:true}),...(frameCodes.includes(code(error))&&{reasonCode:code(error)})});
     }
     throw error;
    }
   }
  }};
  await run(steps);
 }finally{await page.context().close();}
 controlCompleted.add(1);
 } catch(error) {
  execution.test.abort(code(error));
 }
}
`;
}
