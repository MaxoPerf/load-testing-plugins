/** Shared by the Node browser exporters. Each engine supplies its own native driver. */
export function nodeControlPlugin(hostCapture=false):string {
  return String.raw`
import {randomUUID} from 'node:crypto';
import {createReadStream,writeSync} from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';
const journey=name=>import(new URL(name,new URL(runtimeModule,import.meta.url)));
const {parseStrictJson}=await journey('strict-json.js');
const stop=new AbortController();
for(const name of ['SIGINT','SIGTERM'])process.on(name,()=>stop.abort());
const port=process.env.MINIPERF_RUNTIME_PORT,token=process.env.MINIPERF_RUNTIME_TOKEN;
const protocol=process.env.MINIPERF_RUNTIME_PROTOCOL;
if(protocol!=='3'||!port||!/^[1-9][0-9]{0,4}$/.test(port)||Number(port)>65535||!token)
  throw Error('Invalid runtime host');
delete process.env.MINIPERF_RUNTIME_TOKEN;
delete process.env.MINIPERF_RUNTIME_PORT;
const endpoint='http://127.0.0.1:'+port+'/v3/control';

async function readJson(stream){
  const chunks=[];
  let size=0;
  for await(const chunk of stream){
    size+=chunk.byteLength;
    if(size>65536)throw Error('Runtime input too large');
    chunks.push(chunk);
  }
  return parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(Buffer.concat(chunks)));
}
const secrets=await readJson(createReadStream('',{fd:3,signal:limited(stop.signal,20000)}));
if(!Array.isArray(secrets)||!secrets.every(value=>typeof value==='string'))throw Error('Invalid secret input');

async function frame(kind,fields,signal=stop.signal){
  if(signal.aborted){
    // Nothing left this worker. A caller can tell this apart from a lost reply.
    const late=Error(stop.signal.aborted?'RUNTIME_AI_CANCELLED':'RUNTIME_AI_TIMEOUT');
    late.unsent=true;
    throw late;
  }
  const body=JSON.stringify({schemaVersion:3,kind,...fields});
  if(Buffer.byteLength(body)>2*1024*1024)throw Error('Runtime frame too large');
  const response=await fetch(endpoint,{method:'POST',redirect:'error',body,
    headers:{'content-type':'application/json',authorization:'Bearer '+token},
    signal:limited(signal,20000)});
  if(response.status!==200||!response.body){
    await response.body?.cancel();
    throw Error('Runtime host rejected '+kind);
  }
  const reply=await readJson(response.body);
  if(reply?.schemaVersion!==3||(kind==='observation'?
    reply.kind!=='decision'||Object.keys(reply).length!==4||!Object.hasOwn(reply,'value')||reply.observationId!==fields.observationId:
    reply.kind!=='acknowledgement'||Object.keys(reply).length!==2))
    throw Error('Invalid runtime host response');
  return reply;
}
await frame('handshake',{capability:'aiControlV1'});

async function runControls(rows,driver,{user=1,iteration=1}={}){
  const scope={user:{id:user},iteration:{id:iteration},step:{}};
  const {condition}=await journey('conditions.js');
  const {assign}=await journey('variables.js');
  async function walk(items,loop,signal){
    for(const row of items){
      signal.throwIfAborted();
      if(row.kind==='ifValue'){
        const yes=condition(row.condition)(scope);
        await walk(yes?row.then:row.else,loop,signal);
      }else if(row.kind==='assert'){
        if(!condition(row.condition)(scope))throw Error('Journey assertion failed');
      }else if(row.kind==='transaction'){
        await walk(row.steps,loop,signal);
      }else if(row.kind==='repeat'){
        const parent=scope.loop;
        for(let i=0;i<row.count;i++){
          if(i%128===0)await delay(0,undefined,{signal});
          scope.loop={index:i,number:i+1,count:row.count,first:i===0,last:i===row.count-1,parent};
          await walk(row.steps,[...loop,i+1],signal);
        }
        scope.loop=parent;
      }else if(row.node)await visit(row,loop,signal);
      else if(process.env.MINIPERF_RUNTIME_SAMPLES==='1'){
        const timestampMs=Date.now(),start=performance.now();
        let passed=false;
        try {
          await driver.action(row,scope,signal);
          passed=true;
        }finally{
          const elapsedMs=Math.round(performance.now()-start);
          const line=JSON.stringify({timestampMs,elapsedMs,passed,label:row.kind})+'\n';
          if(writeSync(4,line)!==Buffer.byteLength(line))throw Error('Incomplete action timing');
        }
      }else await driver.action(row,scope,signal);
    }
    signal.throwIfAborted();
  }

  async function visit(row,loop,parent){
    const {node,kind}=row,visitId=randomUUID();
    // The host starts this visit's clock when it accepts visit-start, so the budget starts there too.
    let signal=parent,expiresAt=Infinity;
    let observationId=null,bodyCount=0,skippedSlots=kind==='while'?[row.bodySlot]:kind==='if'||kind==='switch'?node.children:[],saved,staleObservationId;
    let exhausted=false;
    const finish=outcome=>frame('terminal',{visitId,observationId,outcome,bodyCount,skippedSlots,...(outcome==='operational_failure'&&{staleObservationId,...(exhausted&&{exhausted:true})})},limited(outcome==='passed'?signal:new AbortController().signal,5000));
    async function enterBody(){
      skippedSlots=[];
      const outer=scope.loop;
      bodyCount++;
      scope.loop={number:bodyCount,index:bodyCount-1,first:bodyCount===1,count:node.maxAttempts,last:bodyCount===node.maxAttempts,parent:outer};
      try{await walk(row.steps,[...loop,bodyCount],signal);}finally{scope.loop=outer;}
    }
    async function check(attempt){
      signal.throwIfAborted();
      let reply,confirmed=false;
      const send=async(evidence,active=signal)=>{
        if(reply||!evidence?.observationId||evidence.mode!=='decide')throw Error('Invalid browser evidence');
        observationId=evidence.observationId;
        reply=await frame('observation',{visitId,observationId,attempt,${hostCapture?"evidence:{kind:'capture'}":'evidence'}},active);
        if(node.labels?typeof reply.value!=='string'||!node.labels.includes(reply.value):typeof reply.value!=='boolean')
          throw Error('RUNTIME_AI_DECISION_INVALID');
        return reply;
      };
      const confirm=async(id,value,active=signal)=>{
        if(confirmed||!reply||id!==observationId||value!==reply.value)throw Error('RUNTIME_AI_TARGET_CHANGED');
        await frame('acknowledgement',{visitId,observationId},active);
        confirmed=true;
      };
      let value;
      try{value=await driver.observe(node,send,confirm,signal);}
      catch(error){
        if(reply&&error.message==='RUNTIME_AI_TARGET_CHANGED'){
          staleObservationId=observationId;
          if(kind==='while'&&!bodyCount)skippedSlots=[row.bodySlot];
        }
        throw error;
      }
      signal.throwIfAborted();
      if(!confirmed||value!==reply.value)throw Error('RUNTIME_AI_RECEIPT_UNCONFIRMED');
      return value;
    }
    let closing=false;
    try{
      // A refused or lost visit-start still gets a failure receipt that lists every skipped slot.
      await frame('visit-start',{visitId,nodeId:node.id,path:node.path,user,iteration,loop},parent);
      if(node.timeoutMs){
        // Keep the timer's controller reachable; a weakly held timeout signal may never fire.
        const limit=new AbortController();
        setTimeout(()=>limit.abort(new DOMException('The operation was aborted due to timeout','TimeoutError')),node.timeoutMs).unref();
        signal=AbortSignal.any([parent,limit.signal]);expiresAt=Date.now()+node.timeoutMs;
      }
      if(node.destination)assign(scope,node.destination,undefined);
      const max=node.maxAttempts??1;
      for(let attempt=1;attempt<=max;attempt++){
        signal.throwIfAborted();
        if(kind==='until')await enterBody();
        const value=await check(attempt);
        if(kind==='decide'){saved=value;break;}
        if(kind==='if'||kind==='switch'){
          const slot=kind==='if'?(value?'then':'else'):'cases.'+value;
          skippedSlots=node.children.filter(key=>key!==slot);
          await walk(kind==='if'?row[slot]:row.cases[value],loop,signal);
          break;
        }
        if(kind==='while'){
          if(!value){if(!bodyCount)skippedSlots=[row.bodySlot];break;}
          await enterBody();
        }else if(value)break;
        if(attempt===max){
          exhausted=true;
          throw Error('RUNTIME_AI_ATTEMPTS_EXHAUSTED');
        }
        await delay(node.intervalMs,undefined,{signal});
      }
      signal.throwIfAborted();
      closing=true;
      await finish('passed');
    }catch(error){
      // A passed receipt that left this worker is never followed by a second terminal.
      if(!closing||error.unsent)await finish(stop.signal.aborted?'cancelled':'operational_failure');
      if(stop.signal.aborted)throw Error('RUNTIME_AI_CANCELLED');
      // A host that already expired this visit refuses late frames; that is the deadline, not a control failure.
      if(signal.aborted||(!/^RUNTIME_AI_[A-Z_]+$/.test(error?.message)&&Date.now()>=expiresAt-20))throw Error('RUNTIME_AI_TIMEOUT');
      throw error;
    }
    signal.throwIfAborted();
    if(node.destination)assign(scope,node.destination,saved);
  }
  await walk(rows,[],stop.signal);
}
// AbortSignal.timeout is held weakly, and Node 22 can collect it before it fires. Keep the timer's own controller alive instead.
function limited(parent,ms){
  const limit=new AbortController();
  setTimeout(()=>limit.abort(new DOMException('The operation was aborted due to timeout','TimeoutError')),ms).unref();
  return AbortSignal.any([parent,limit.signal]);
}
`;
}

interface PlaywrightOptions {
  origin:string;
  runtimeModule:string;
  playwrightModule:string;
  hostCapture?:boolean;
  browser?:'chrome'|'chromium';
  user?:number;
  iteration?:number;
}

/** Emit a standalone Node module from the reviewed, normalized control tree. */
export function playwrightRuntimePlugin(steps:unknown[],options:PlaywrightOptions):string {
  const {origin,runtimeModule,playwrightModule,browser='chrome',user=1,iteration=1}=options;
  if(browser!=='chrome'&&browser!=='chromium')throw Error('Unsupported reviewed browser');
  const url=new URL(origin);
  if(!['http:','https:'].includes(url.protocol)||url.origin!==origin)throw Error('Expected canonical reviewed origin');
  if(![user,iteration].every(n=>Number.isSafeInteger(n)&&n>0))throw Error('Expected positive user and iteration');
  return `import playwright from ${JSON.stringify(playwrightModule)};
import {evaluateRuntime} from ${JSON.stringify(runtimeModule)};
const runtimeModule=${JSON.stringify(runtimeModule)};
const steps=${JSON.stringify(steps)},origin=${JSON.stringify(origin)};
${nodeControlPlugin(options.hostCapture)}
const {chromium}=playwright;
const browser=${options.hostCapture?
  "await chromium.connectOverCDP(process.env.MINIPERF_CONTROL_BROWSER_WS,{timeout:10000})":`await chromium.launch({headless:true,channel:${JSON.stringify(browser)},
  executablePath:${browser==='chrome'?'process.env.MINIPERF_TEST_CHROME':'process.env.MINIPERF_RUNTIME_CHROMIUM_PATH??chromium.executablePath()'},
  handleSIGINT:false,handleSIGTERM:false,timeout:20000})`};
try {
  const context=await browser.newContext({viewport:{width:800,height:600},serviceWorkers:'block'});
  context.setDefaultTimeout(15000);
  const {interpolate}=await journey('variables.js');
  const tabs=[];
  let page,current,unexpected=false,opening=false;
  context.on('page',created=>{
    if(opening){
      tabs.push(created);opening=false;
      created.opener().then(opener=>{if(opener){unexpected=true;created.close().catch(()=>{});}}).catch(()=>{unexpected=true;});
    }
    else{unexpected=true;created.close().catch(()=>{});}
  });
  await context.route('**/*',route=>{
    const request=route.request();
    if(request.isNavigationRequest()){
      let owned=false;
      // A popup's first request is issued before its frame exists, so frame() throws: not one of our tabs.
      try{owned=tabs.includes(request.frame().page());}catch{}
      if(!owned){
        unexpected=true;
        return route.abort();
      }
    }
    return route.continue();
  });
  const allowed=text=>{
    const url=URL.parse(text);
    return url&&['http:','https:'].includes(url.protocol)&&url.origin===origin&&!url.username&&!url.password;
  };
  function checkPage(){
    if(unexpected||context.pages().length!==tabs.length||tabs.some(tab=>tab.isClosed())||!allowed(page.url()))
      throw Error('RUNTIME_AI_TARGET_CHANGED');
    for(let frame=current;frame;frame=frame.parentFrame())
      if(frame.isDetached()||!allowed(frame.url()))throw Error('RUNTIME_AI_TARGET_CHANGED');
  }
  async function open(){
    opening=true;
    try{page=await context.newPage();}finally{opening=false;}
    current=page.mainFrame();
    // Playwright routes alone see only the first navigation in a redirect chain.
    const cdp=await context.newCDPSession(page);
    cdp.on('Fetch.requestPaused',event=>{
      const {requestId}=event;
      const deny=!allowed(event.request.url)||!!event.redirectedRequestId;
      if(deny)unexpected=true;
      const request=deny?cdp.send('Fetch.failRequest',{requestId,errorReason:'BlockedByClient'}):
        cdp.send('Fetch.continueRequest',{requestId});
      request.catch(()=>{unexpected=true;});
    });
    await cdp.send('Fetch.enable',{patterns:[{resourceType:'Document'}]});
  }
  function abort(){context.close().catch(()=>{});}
  async function guarded(signal,work){
    signal.throwIfAborted();
    signal.addEventListener('abort',abort,{once:true});
    try{
      const value=await work();
      signal.throwIfAborted();
      checkPage();
      return value;
    }finally{signal.removeEventListener('abort',abort);}
  }
  const driver={
    action(row,scope,signal){
      const actionSignal=row.kind==='scriptEval'?limited(signal,15000):signal;
      return guarded(actionSignal,async()=>{
        if(row.kind!=='go'||page.url()!=='about:blank')checkPage();
        switch(row.kind){
          case 'go':
          case 'openWindow':
            if(!allowed(row.url))throw Error('Unapproved navigation');
            if(row.kind==='openWindow')await open();
            signal.throwIfAborted();
            await page.goto(row.url);
            current=page.mainFrame();
            break;
          case 'closeWindow':
          case 'switchWindow':{
            const index=row.target===true?tabs.indexOf(page):row.target;
            if(!tabs[index])throw Error('Missing tab');
            if(row.kind==='closeWindow'){
              if(tabs.length===1)throw Error('Cannot close last tab');
              const [closed]=tabs.splice(index,1);
              await closed.close();
              if(page===closed)page=tabs[0];
            }else page=tabs[index];
            current=page.mainFrame();
            await page.bringToFront();
            break;
          }
          case 'switchFrame':{
            const target=interpolate(row.selector,scope);
            if(target==='default')current=page.mainFrame();
            else if(target==='parent')current=current.parentFrame()??page.mainFrame();
            else{
              const selector=/^index=\\d+$/.test(target)?current.locator('iframe').nth(Number(target.slice(6))):
                target.startsWith('name=')?current.locator('iframe[name='+JSON.stringify(target.slice(5))+']'):current.locator(target);
              const owner=await selector.elementHandle();
              try{current=await owner.contentFrame();}finally{await owner.dispose();}
              if(!current)throw Error('Expected child frame');
            }
            break;
          }
          case 'click':
            await current.locator(interpolate(row.selector,scope)).click();
            break;
          case 'scriptEval':
            await current.evaluate('(() => {'+row.code+'\\n})()');
            break;
          default:throw Error('Invalid browser action');
        }
      }).catch(error=>{
        if(actionSignal.aborted&&!signal.aborted)throw Error('RUNTIME_AI_TIMEOUT');
        throw error;
      });
    },
    observe(node,send,confirm,signal){
      return guarded(signal,async()=>{
        checkPage();
        // The parent screenshot masks child frames. Never use it to answer
        // a question asked inside a child frame.
        if(current!==page.mainFrame())throw Error('RUNTIME_AI_EVIDENCE_UNAVAILABLE');
        return evaluateRuntime({action:'decide',instruction:'Evaluate the reviewed control'},page,
          (_instruction,evidence,active)=>send(evidence,active),signal,
          {requiredOrigin:origin,secrets,labels:node.labels,checkSource:checkPage,confirmControl:confirm});
      });
    },
  };
  await open();
  await runControls(steps,driver,${JSON.stringify({user,iteration})});
}catch(error){
  // Playwright call logs may include target data. Surface bounded codes only.
  if(/^RUNTIME_AI_[A-Z_]+$/.test(error?.message))throw error;
  // A fetch or signal that ran out of time is the deadline, not a failure of the reviewed page.
  if(error?.name==='TimeoutError'||error?.name==='AbortError')throw Error(stop.signal.aborted?'RUNTIME_AI_CANCELLED':'RUNTIME_AI_TIMEOUT');
  throw Error('Playwright control failed ('+(/^[A-Za-z]{1,40}$/.test(error?.name)?error.name:'Error')+'). Check the reviewed page, action and runtime host.');
}finally{await browser.close();}
`;
}
