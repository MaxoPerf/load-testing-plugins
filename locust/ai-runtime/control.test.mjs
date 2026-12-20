import assert from 'node:assert/strict';
import {locustRuntimePlugin} from './plugin.ts';

assert.throws(()=>locustRuntimePlugin([],1000));
assert.throws(()=>locustRuntimePlugin(['bad name'],1000,true));
assert.throws(()=>locustRuntimePlugin([],0,true));
assert.doesNotMatch(locustRuntimePlugin(['book'],1000),/aiControlV1|\/v3\/control/);
const source=locustRuntimePlugin([],1000,true);
assert.equal(source,locustRuntimePlugin([],1000,true));
for(const marker of ['aiControlV1','/v3/control','run_controls(','secrets.token_hex(16)','object_pairs_hook='])
  assert.ok(source.includes(marker));

// Exercise evidence protection with isolated stubs, including repeated raw cookies.
import {spawnSync} from 'node:child_process';
const python = String.raw`
import sys, types
gevent=types.ModuleType('gevent'); sys.modules['gevent']=gevent
locust=types.ModuleType('locust'); sys.modules['locust']=locust
class Event:
 def add_listener(self, f): return f
locust.events=types.SimpleNamespace(init=Event(),request=Event())
clients=types.ModuleType('locust.clients'); clients.ResponseContextManager=type('ResponseContextManager',(),{}); sys.modules['locust.clients']=clients
sys.modules['locust.contrib']=types.ModuleType('locust.contrib')
fast=types.ModuleType('locust.contrib.fasthttp'); fast.FastResponse=type('FastResponse',(),{}); sys.modules['locust.contrib.fasthttp']=fast
exc=types.ModuleType('locust.exception')
for n in ('RescheduleTask','StopTest','StopUser'): setattr(exc,n,type(n,(Exception,),{}))
sys.modules['locust.exception']=exc
ns={}; exec(${JSON.stringify(source)},ns)
class Headers:
 def getlist(self, name): return ['session=example1; Expires=Wed, 21 Oct 2030 07:28:00 GMT', 'lang=en']
response=types.SimpleNamespace(headers={'Set-Cookie':'session=example1, lang=en'},raw=types.SimpleNamespace(headers=Headers()),request=types.SimpleNamespace(headers={}))
for body in ('example1','en'):
 try: ns['_protect'](response,body,'token')
 except ValueError: pass
 else: raise AssertionError('cookie value leaked')
response=types.SimpleNamespace(headers={'X-Auth':'opaque'},request=types.SimpleNamespace(headers={}))
try: ns['_protect'](response,'opaque','token')
except ValueError: pass
else: raise AssertionError('header value leaked')
import os
os.environ.update(MINIPERF_RUNTIME_PORT='3456',MINIPERF_RUNTIME_TOKEN='x'*43,MINIPERF_RUNTIME_PROTOCOL='3')
class Timer:
 def __init__(self,*args): pass
 def __enter__(self): pass
 def __exit__(self,*args): pass
gevent.Timeout=Timer; gevent.sleep=lambda _: None
count=[0]; terminals=[]
def frame(kind, **kw):
 if kind=='observation':
  count[0]+=1
  return count[0]==2
 if kind=='terminal': terminals.append(kw)
ns['_frame']=frame
seen=[]
def send(node,scope):
 if node['kind']=='request':
  seen.append(dict(scope)); scope['item']='local'
 return types.SimpleNamespace(status_code=200,_content=b'ok',headers={},request=types.SimpleNamespace(headers={},method='GET'))
loop=[dict(kind='until',id='loop',path='steps[0]',maxAttempts=2,intervalMs=0,children={'steps':[dict(kind='request')]},refresh={})]
root={'outer':'kept'}
ns['run_controls'](loop,1,1,send,root)
assert seen==[{'outer':'kept'},{'outer':'kept'}] and root=={'outer':'kept'}
bad=[dict(kind='request'),dict(kind='if',id='if',path='steps[1]',children={'then':[], 'else':[]})]
def unsafe(node,scope):
 return types.SimpleNamespace(status_code=200,_content=b'opaque',headers={'X-CSRF':'opaque'},request=types.SimpleNamespace(headers={},method='GET'))
try: ns['run_controls'](bad,1,1,unsafe,{})
except exc.StopTest: pass
else: raise AssertionError('unsafe evidence accepted')
assert terminals[-1]['skippedSlots']==['then','else']
for kind in ('waitFor','until'):
 children={'steps':[dict(kind='request')]} if kind=='until' else {}
 items=[dict(kind=kind,id='poll',path='steps[0]',maxAttempts=1,refresh={},children=children)]
 for decision in (False,None,True):
  def poll_frame(kind, **fields):
   if kind=='observation': return decision
   if kind=='acknowledgement' and decision is None: raise ValueError()
   if kind=='terminal': terminals.append(fields)
  ns['_frame']=poll_frame
  try: ns['run_controls'](items,1,1,send,{})
  except exc.StopTest: assert decision is not True
  else: assert decision is True
  terminal=terminals[-1]
  assert terminal.get('exhausted') is (True if decision is False else None)
  assert terminal['outcome']==('passed' if decision is True else 'operational_failure')
  assert terminal['bodyCount']==(1 if kind=='until' else 0)
# A HEAD reply is bodyless and its type belongs to the resource, so it is not unsupported evidence.
def plain(method): return types.SimpleNamespace(status_code=200,_content=b'',headers={'Content-Type':'text/html'},request=types.SimpleNamespace(headers={},method=method))
ns['_protect'](plain('HEAD'),'','token')
try: ns['_protect'](plain('GET'),'','token')
except ValueError: pass
else: raise AssertionError('unsupported type accepted')
# A refused visit-start still reports every skipped slot.
def refuse(kind, **fields):
 if kind=='visit-start': raise ValueError()
 if kind=='terminal': terminals.append(fields)
ns['_frame']=refuse
try: ns['run_controls']([dict(kind='if',id='if',path='steps[0]',children={'then':[],'else':[]})],1,1,send,{})
except exc.StopTest: pass
else: raise AssertionError('refused visit-start accepted')
assert terminals[-1]['outcome']=='operational_failure' and terminals[-1]['observationId'] is None
assert terminals[-1]['skippedSlots']==['then','else']

`;
assert.doesNotMatch(locustRuntimePlugin(['check'],1000),/\/v2\/authorize/);
assert.throws(()=>locustRuntimePlugin(['check'],1000,false,['check']));
assert.throws(()=>locustRuntimePlugin([],1000,false,['bad name']));
const grantSource=locustRuntimePlugin([],1000,false,['order']);
const grantChecks=String.raw`
import re, json
from email.message import Message
ns={}; exec(${JSON.stringify(grantSource)},ns)
os.environ.update(MINIPERF_RUNTIME_PORT='3456',MINIPERF_RUNTIME_TOKEN='x'*43,MINIPERF_RUNTIME_PROTOCOL='2')
gevent.Timeout=Timer
attempts=[]
step=dict(id='order',method='GET',url='https://example.test/orders',status=200)
approval=b'{"outcome":"authorized"}'
body,status,stale=approval,200,False
class Connection:
 def __init__(self,host,port,timeout):
  assert (host,port,timeout)==('127.0.0.1',3456,1)
 def request(self,method,path,payload,headers):
  assert method=='POST' and path=='/v2/authorize'
  assert headers['Authorization']=='Bearer '+'x'*43 and headers['Content-Type']=='application/json'
  assert json.loads(payload)==dict(stepId='order',scenario='shop',vu=2,iteration=0,method='GET',
                                   url=step['url'],status=200,followRedirects=False)
  attempt=headers['X-MiniPerf-Attempt']
  assert re.fullmatch('[a-f0-9]{32}',attempt)
  attempts.append(attempt)
 def getresponse(self):
  self.headers=Message()
  self.headers['X-MiniPerf-Attempt']=attempts[0] if stale else attempts[-1]
  self.status=status
  return self
 def __enter__(self): return self
 def __exit__(self,*args): pass
 def close(self): pass
 def read(self,limit):
  self.length=0
  return body[:limit]
ns['HTTPConnection']=Connection
def authorize(): ns['authorize'](step,2,0,'shop')
def rejects():
 try: authorize()
 except exc.StopTest: return
 raise AssertionError('Invalid approval accepted')
authorize()
for body in (b'{"outcome":"pass"}',b'{"outcome":"deny","outcome":"authorized"}',b'{"outcome":"authorized","more":true}'):
 rejects()
body,status=approval,307
rejects()
status,stale=200,True
rejects()
assert len(attempts)==len(set(attempts))==6
os.environ['MINIPERF_RUNTIME_PROTOCOL']='1'
rejects()
assert len(attempts)==6
print('Locust control and request authorization checks passed')
`;
const tests=python+grantChecks;
if(process.argv.includes('--emit-python'))process.stdout.write(tests);
else {
  const result=spawnSync('python3',['-IB','-'],{input:tests,encoding:'utf8',timeout:30000});
  if(result.error)throw result.error;
  assert.equal(result.status,0,result.stderr);
}
