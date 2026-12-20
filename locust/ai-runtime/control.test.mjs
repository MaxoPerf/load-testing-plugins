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
ns={}; exec(sys.stdin.read(),ns)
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

`;
const result=spawnSync('python3',['-c',python],{input:source,encoding:'utf8'});
assert.equal(result.status,0,result.stderr);
