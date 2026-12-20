/** A standalone k6 module. The launcher supplies bridge credentials only to the worker. */
export function k6RuntimePlugin(stepIds:readonly string[],timeoutMs:number,controls=false,requestIds:readonly string[]=[]):string {
  if(typeof controls!=='boolean'||!Array.isArray(stepIds)||!Array.isArray(requestIds))
    throw Error('Invalid k6 runtime options');
  const ids=[...stepIds,...requestIds];
  const grants=requestIds.length>0;
  if((!ids.length&&!controls)||new Set(ids).size!==ids.length||
     ids.some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct k6 runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid k6 runtime timeout');
  const evidence=`  const {status,body}=response;
  if(!Number.isInteger(status)||status<100||status>599||!fits(body,32768))
    exec.test.abort('Invalid or oversized MiniPerf runtime response evidence');
  protect(response,token);
  ${grants?'':'const '}payload=JSON.stringify({stepId,vu:exec.vu.idInTest,iteration,scenario,status,body});`;
  const payload=grants?`  let payload;
  if(request){
    if(protocol!=='2')exec.test.abort('Expected MiniPerf runtime protocol 2');
    const {method,url,status}=request;
    payload=JSON.stringify({stepId,vu:exec.vu.idInTest,iteration,scenario,method,url,status,followRedirects:false});
  }else{
${evidence.replace(/^/gm,'  ')}
  }`:evidence;
  return String.raw`import http from 'k6/http';
import exec from 'k6/execution';
import encoding from 'k6/encoding';
import crypto from 'k6/crypto';
import {check,fail${controls?',sleep':''}} from 'k6';

const steps=new Set(${JSON.stringify(stepIds)});${grants?`
const requests=new Set(${JSON.stringify(requestIds)});`:''}
const metric='checks{miniperf_internal:runtime}';
export const runtimeThresholds={[metric]:['rate==1']};

export function fits(value,limit){
  if(typeof value!=='string'||value.length>limit)return false;
  // Each UTF-16 code unit needs at most three bytes. Measure only near the limit.
  return value.length*3<=limit || Math.floor(encoding.b64encode(value,'rawstd').length*3/4)<=limit;
}

// Headers stay in the VU. Check the original response and decoded JSON strings
// for echoed credentials before sharing even the body with the bridge.
function protect(response,token){
  const values=new Set([token]);
  let contentType;
  ${controls?"// A HEAD reply describes the resource a GET would return. Its type is not evidence.\n  const head=response.request.method==='HEAD' && response.body==='';\n  ":''}for(const source of [response,response.request]){
    for(const [name,value] of Object.entries(source.headers)){
      if(source===response && name.toLowerCase()==='content-type'${controls?' && !head':''}){
        if(contentType!==undefined)exec.test.abort('Ambiguous MiniPerf runtime evidence');
        contentType=value.split(';',1)[0].trim().toLowerCase();
        if(contentType!=='text/plain' && !/^application\/(?:[\w.-]+\+)?json$/.test(contentType))
          exec.test.abort('Unsupported MiniPerf runtime evidence');
      }
      if(!/password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|email|phone|(?:^|[-_ ])(?:auth|pwd|key|csrf|xsrf|jwt)(?:$|[-_ ])/i.test(name))continue;
      for(const field of [].concat(value)){
        values.add(field);
        values.add(field.replace(/^(?:bearer|basic)\s+/i,''));
        if(/cookie/i.test(name)){
          // A cookie header holds name=value pairs. Only the first pair of each Set-Cookie is a value.
          const pairs=/^set-cookie$/i.test(name)?field.split(/,(?=\s*[^;,=\s]+=)/).map(part=>part.split(';',1)[0]):field.split(';');
          for(const pair of pairs){const eq=pair.indexOf('=');if(eq>0)values.add(pair.slice(eq+1).trim().replace(/^"|"$/g,''));}
        }
      }
    }
    for(const cookies of Object.values(source.cookies||{}))
      for(const cookie of cookies)values.add(cookie.value);
  }
  function inspect(text){
    for(const secret of values)if(secret && text.includes(secret))
      exec.test.abort('Unsafe MiniPerf runtime evidence');
  }
  inspect(response.body);
  ${controls?"if(head)return;\n  ":''}if((contentType||'').endsWith('json') || /^\s*[\[{"]/.test(response.body)){
    JSON.parse(response.body,(key,value)=>{
      inspect(key);
      if(typeof value==='string')inspect(value);
      return value;
    });
  }
}

function verdict(stepId,response,iteration,scenario,action,deadline=Infinity${grants?",request":""}){
  const port=__ENV.MINIPERF_RUNTIME_PORT, token=__ENV.MINIPERF_RUNTIME_TOKEN;
  const protocol=${controls?"__ENV.MINIPERF_RUNTIME_PROTOCOL==='3'?'2':":''}__ENV.MINIPERF_RUNTIME_PROTOCOL;
  if(protocol!==undefined && protocol!=='1' && protocol!=='2')
    exec.test.abort('Unsupported MiniPerf runtime protocol');
  const options=exec.test.options;
  if(!${grants?'(request?requests:steps)':'steps'}.has(stepId) || !/^[1-9][0-9]{0,4}$/.test(port) || Number(port)>65535 ||
     !/^[A-Za-z0-9_-]{32,128}$/.test(token) || options.httpDebug || options.hosts ||
     !options.thresholds || !options.thresholds[metric] || !options.thresholds[metric].includes('rate==1'))
    exec.test.abort('Invalid MiniPerf runtime configuration');
${payload}
  if(!fits(payload,131072))exec.test.abort('Oversized MiniPerf runtime request');

  const headers={'Content-Type':'application/json',Authorization:'Bearer '+token};
  const path=${grants?"request?'/v2/authorize':":''}protocol==='2'?'/v2/evaluate':'/evaluate';
  let attempt;
  if(protocol==='2'){
    const bytes=new Uint8Array(crypto.randomBytes(16));
    if(bytes.length!==16)exec.test.abort('Invalid MiniPerf runtime attempt');
    attempt=Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('');
    headers['X-MiniPerf-Attempt']=attempt;
  }
  if(deadline<=Date.now())exec.test.abort('MiniPerf runtime bridge timed out');
  // Never send the application's cookies, follow redirects or inherit a discarded response body.
  const reply=http.post('http://127.0.0.1:'+port+path,payload,{
    headers,
    timeout:Math.min(${timeoutMs},deadline-Date.now())+'ms',redirects:0,jar:new http.CookieJar(),responseType:'text',
    tags:{name:'__miniperf_runtime',miniperf_internal:'runtime'}
  });
  if(Date.now()>=deadline)exec.test.abort('MiniPerf runtime bridge timed out');
  if(reply.error_code===1050 || reply.status===504)exec.test.abort('MiniPerf runtime bridge timed out');
  if(reply.status!==200)exec.test.abort('MiniPerf runtime bridge unavailable');
  if(protocol==='2'){
    // k6 joins repeated response headers with commas. Require one exact value.
    const echoes=Object.keys(reply.headers).filter(key=>key.toLowerCase()==='x-miniperf-attempt');
    if(echoes.length!==1 || reply.headers[echoes[0]]!==attempt)
      exec.test.abort('Invalid MiniPerf runtime acknowledgement');
  }
  ${grants?String.raw`if(request){
    if(reply.body!=='{"outcome":"authorized"}')
      exec.test.abort('Invalid MiniPerf request authorization');
    return true;
  }
  `:''}if(action){
    // act, type and read accept only their own kind of answer.
    const answer=JSON.parse(reply.body);
    const expected=action==='read'?['outcome','value']:['outcome','method','url'];
    if(answer.outcome!==(action==='read'?'value':'request') || Object.keys(answer).join()!==expected.join() ||
       expected.some(key=>typeof answer[key]!=='string'))
      exec.test.abort('Invalid MiniPerf runtime answer');
    return answer;
  }
  // The bridge has exactly one field. JSON.parse alone accepts duplicate, conflicting outcomes.
  const decision=/^\s*\{\s*"outcome"\s*:\s*"(pass|fail)"\s*\}\s*$/.exec(reply.body);
  if(!decision)exec.test.abort('Invalid MiniPerf runtime verdict');
  return decision[1]==='pass';
}

// The exporter preserves MiniPerf's original name and per-user iteration.
export function evaluate(stepId,response,iteration=exec.scenario.iterationInTest,scenario=exec.scenario.name,action,deadline=Infinity){
  let result;
  try { result=verdict(stepId,response,iteration,scenario,action,deadline); }
  catch { exec.test.abort('MiniPerf runtime evaluation failed'); }
  if(!check(result,{['MiniPerf runtime '+stepId]:value=>value!==false},{miniperf_internal:'runtime'}))
    fail('MiniPerf runtime assertion failed');
  return result;
}
`+(grants?authorizationSource:'')+(controls?controlSource(timeoutMs):'');
}

const authorizationSource=String.raw`
export function authorize(step,iteration,scenario){
  try {
    verdict(step.id,null,iteration,scenario,undefined,Infinity,step);
    check(true,{['MiniPerf runtime '+step.id]:v=>v},{miniperf_internal:'runtime'});
  } catch {
    exec.test.abort('MiniPerf request authorization failed');
  }
}
`;

function controlSource(timeoutMs:number){
  return String.raw`
function nonce(){
  const bytes=new Uint8Array(crypto.randomBytes(16));
  if(bytes.length!==16)throw Error();
  return Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('');
}

function remaining(deadline){
  const ms=deadline-Date.now();
  if(ms<=0)throw Error('MiniPerf control timed out');
  return ms;
}

function frame(kind,fields,deadline,labels){
  const payload=JSON.stringify({schemaVersion:3,kind,...fields});
  if(!fits(payload,131072))throw Error();
  const reply=http.post('http://127.0.0.1:'+__ENV.MINIPERF_RUNTIME_PORT+'/v3/control',payload,{
    headers:{'Content-Type':'application/json',Authorization:'Bearer '+__ENV.MINIPERF_RUNTIME_TOKEN},
    timeout:Math.min(${timeoutMs},remaining(deadline))+'ms',redirects:0,jar:new http.CookieJar(),
    responseType:'text',tags:{name:'__miniperf_runtime',miniperf_internal:'runtime'}
  });
  remaining(deadline);
  if(reply.status!==200||!fits(reply.body,8192))throw Error();
  const answer=JSON.parse(reply.body);
  // Only booleans and literal case labels can be returned. Reject duplicate fields too.
  if(JSON.stringify(answer)!==reply.body.replace(/\s/g,'') || answer.schemaVersion!==3)throw Error();
  if(kind!=='observation'){
    if(answer.kind!=='acknowledgement'||Object.keys(answer).length!==2)throw Error();
    return;
  }
  if(answer.kind!=='decision'||answer.observationId!==fields.observationId||Object.keys(answer).length!==4||
     (labels?typeof answer.value!=='string'||!labels.includes(answer.value):typeof answer.value!=='boolean'))throw Error();
  return answer.value;
}

// The native request callback owns application traffic and returns its response.
// A new scope for every step list keeps evidence out of sibling branches.
export function runControls(items,user,iteration,send,rootScope){
  const saved=new Map();
  function sequence(items,loop,deadline,scope){
    let response;
    for(const node of items){
      remaining(deadline);
      if(node.kind==='request')response=send(node,deadline,scope);
      else {
        if(node.kind==='ifValue'){
          const value=saved.get(node.variable), compare=node.equals!==undefined;
          if(typeof value!==(compare?'string':'boolean'))throw Error();
          const matched=compare?value===node.equals:value;
          sequence(node.children[matched?'then':'else']||[],loop,deadline,scope?.fork());
        } else visit(node,response,loop,deadline,scope);
        if(node.kind!=='decide')response=undefined;
      }
    }
  }

  function visit(node,response,loop,parent,scope){
    const {kind,children,destination,labels,maxAttempts=1}=node;
    const deadline=Math.min(parent,Date.now()+(node.timeoutMs??Infinity));
    const visitId=nonce();
    if(destination)saved.delete(destination);
    let observationId=null,bodyCount=0,skippedSlots=Object.keys(children),outcome='operational_failure';
    let exhausted=false;
    const body=()=>{
      skippedSlots=[];
      sequence(children.steps||children.do,loop.concat(++bodyCount),deadline,scope?.fork());
    };
    try {
      // A refused or lost visit-start still gets a failure receipt that lists every skipped slot.
      frame('visit-start',{visitId,nodeId:node.id,path:node.path,user,iteration,loop},deadline);
      for(let attempt=1;attempt<=maxAttempts;attempt++){
        if(attempt>1)sleep(Math.min(node.intervalMs,remaining(deadline))/1000);
        remaining(deadline);
        if(kind==='until')body();
        remaining(deadline);
        if(node.refresh)response=send(node,deadline,scope);
        const {status,body:text}=response;
        if(!Number.isInteger(status)||status<100||status>599||!fits(text,32768))throw Error();
        protect(response,__ENV.MINIPERF_RUNTIME_TOKEN);
        observationId=nonce();
        const value=frame('observation',{visitId,observationId,attempt,evidence:{status,body:text}},deadline,labels);
        frame('acknowledgement',{visitId,observationId},deadline);
        if(kind==='decide')saved.set(destination,value);
        else if(kind==='if'||kind==='switch'){
          const key=kind==='switch'?'cases.'+value:value?'then':'else';
          skippedSlots=Object.keys(children).filter(slot=>slot!==key);
          sequence(children[key]||[],loop,deadline,scope?.fork());
        } else if(kind==='while'){
          if(value){body();continue;}
          if(!bodyCount)skippedSlots=Object.keys(children);
        } else if(kind==='until'||kind==='waitFor'){
          if(!value)continue;
        } else throw Error();
        remaining(deadline);
        outcome='passed';
        return;
      }
      remaining(deadline);
      exhausted=true;
      throw Error('MiniPerf control attempts exhausted');
    } finally {
      frame('terminal',{visitId,observationId,outcome,bodyCount,skippedSlots,...(exhausted?{exhausted:true}:{})},outcome==='passed'?deadline:Infinity);
    }
  }

  try {
    const {MINIPERF_RUNTIME_PORT:port,MINIPERF_RUNTIME_TOKEN:token,MINIPERF_RUNTIME_PROTOCOL:protocol}=__ENV;
    const options=exec.test.options;
    if(protocol!=='3'||!/^[1-9][0-9]{0,4}$/.test(port)||Number(port)>65535||!/^[A-Za-z0-9_-]{32,128}$/.test(token)||
       options.httpDebug||options.hosts||!options.thresholds?.[metric]?.includes('rate==1')||
       !Number.isSafeInteger(user)||user<1||!Number.isSafeInteger(iteration)||iteration<1)throw Error();
    frame('handshake',{capability:'aiControlV1'},Infinity);
    check(true,{'MiniPerf runtime ready':v=>v},{miniperf_internal:'runtime'});
    sequence(items,[],Infinity,rootScope);
  } catch {
    exec.test.abort('MiniPerf runtime control failed');
  }
}
`;
}
