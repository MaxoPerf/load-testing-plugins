/** A standalone k6 module. The launcher supplies bridge credentials only to the worker. */
export function k6RuntimePlugin(stepIds:readonly string[],timeoutMs:number):string {
  if(!Array.isArray(stepIds)||!stepIds.length||new Set(stepIds).size!==stepIds.length||
     Array.from(stepIds).some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct k6 runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid k6 runtime timeout');
  return String.raw`import http from 'k6/http';
import exec from 'k6/execution';
import encoding from 'k6/encoding';
import crypto from 'k6/crypto';
import {check,fail} from 'k6';

const steps=new Set(${JSON.stringify(stepIds)});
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
  for(const source of [response,response.request]){
    for(const [name,value] of Object.entries(source.headers)){
      if(source===response && name.toLowerCase()==='content-type'){
        if(contentType!==undefined)exec.test.abort('Ambiguous MiniPerf runtime evidence');
        contentType=value.split(';',1)[0].trim().toLowerCase();
        if(contentType!=='text/plain' && !/^application\/(?:[\w.-]+\+)?json$/.test(contentType))
          exec.test.abort('Unsupported MiniPerf runtime evidence');
      }
      if(!/password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|^pwd$/i.test(name))continue;
      for(const field of [].concat(value)){
        values.add(field);
        values.add(field.replace(/^(?:bearer|basic)\s+/i,''));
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
  if((contentType||'').endsWith('json') || /^\s*[\[{"]/.test(response.body)){
    JSON.parse(response.body,(key,value)=>{
      inspect(key);
      if(typeof value==='string')inspect(value);
      return value;
    });
  }
}

function verdict(stepId,response,iteration,scenario,action){
  const port=__ENV.MINIPERF_RUNTIME_PORT, token=__ENV.MINIPERF_RUNTIME_TOKEN;
  const protocol=__ENV.MINIPERF_RUNTIME_PROTOCOL;
  if(protocol!==undefined && protocol!=='1' && protocol!=='2')
    exec.test.abort('Unsupported MiniPerf runtime protocol');
  const options=exec.test.options;
  if(!steps.has(stepId) || !/^[1-9][0-9]{0,4}$/.test(port) || Number(port)>65535 ||
     !/^[A-Za-z0-9_-]{32,128}$/.test(token) || options.httpDebug || options.hosts ||
     !options.thresholds || !options.thresholds[metric] || !options.thresholds[metric].includes('rate==1'))
    exec.test.abort('Invalid MiniPerf runtime configuration');
  const {status,body}=response;
  if(!Number.isInteger(status)||status<100||status>599||!fits(body,32768))
    exec.test.abort('Invalid or oversized MiniPerf runtime response evidence');
  protect(response,token);
  const payload=JSON.stringify({stepId,vu:exec.vu.idInTest,iteration,scenario,status,body});
  if(!fits(payload,131072))exec.test.abort('Oversized MiniPerf runtime request');

  const headers={'Content-Type':'application/json',Authorization:'Bearer '+token};
  const path=protocol==='2'?'/v2/evaluate':'/evaluate';
  let attempt;
  if(protocol==='2'){
    const bytes=new Uint8Array(crypto.randomBytes(16));
    if(bytes.length!==16)exec.test.abort('Invalid MiniPerf runtime attempt');
    attempt=Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('');
    headers['X-MiniPerf-Attempt']=attempt;
  }
  // Never send the application's cookies, follow redirects or inherit a discarded response body.
  const reply=http.post('http://127.0.0.1:'+port+path,payload,{
    headers,
    timeout:'${timeoutMs}ms',redirects:0,jar:new http.CookieJar(),responseType:'text',
    tags:{name:'__miniperf_runtime',miniperf_internal:'runtime'}
  });
  if(reply.error_code===1050 || reply.status===504)exec.test.abort('MiniPerf runtime bridge timed out');
  if(reply.status!==200)exec.test.abort('MiniPerf runtime bridge unavailable');
  if(protocol==='2'){
    // k6 joins repeated response headers with commas. Require one exact value.
    const echoes=Object.keys(reply.headers).filter(key=>key.toLowerCase()==='x-miniperf-attempt');
    if(echoes.length!==1 || reply.headers[echoes[0]]!==attempt)
      exec.test.abort('Invalid MiniPerf runtime acknowledgement');
  }
  if(action){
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
export function evaluate(stepId,response,iteration=exec.scenario.iterationInTest,scenario=exec.scenario.name,action){
  let result;
  try { result=verdict(stepId,response,iteration,scenario,action); }
  catch { exec.test.abort('MiniPerf runtime evaluation failed'); }
  if(!check(result,{['MiniPerf runtime '+stepId]:value=>value!==false},{miniperf_internal:'runtime'}))
    fail('MiniPerf runtime assertion failed');
  return result;
}
`;
}
