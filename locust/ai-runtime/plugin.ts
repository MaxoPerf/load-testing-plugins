/** A standalone Locust module. Import it before the worker's init event. */
export function locustRuntimePlugin(stepIds:readonly string[],timeoutMs:number,controls=false,requestIds:readonly string[]=[]):string {
  if(typeof controls!=='boolean'||!Array.isArray(stepIds)||!Array.isArray(requestIds))
    throw Error('Invalid Locust runtime options');
  const ids=[...stepIds,...requestIds];
  const grants=requestIds.length>0;
  if((!ids.length&&!controls)||new Set(ids).size!==ids.length||
     ids.some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct Locust runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid Locust runtime timeout');
  const evidence=String.raw`    status = response.status_code
    # Never read an unconsumed stream or include its download in evaluator time.
    cached = '_cached_content' if isinstance(response, FastResponse) else '_content'
    raw = getattr(response, cached, None)
    if not 100 <= status <= 599 or not isinstance(raw, bytes) or len(raw) > 32768:
        raise ValueError()
    body = raw.decode('utf-8')
    _protect(response, body, token)
    payload = json.dumps(dict(stepId=step_id, vu=vu, iteration=iteration, scenario=scenario,
                              status=status, body=body), ensure_ascii=False, separators=(',', ':')).encode()`;
  const payload=grants?`    if request is not None:
        if protocol != '2':
            raise ValueError()
        payload = json.dumps(dict(stepId=step_id, vu=vu, iteration=iteration, scenario=scenario,
                                  method=request['method'], url=request['url'], status=request['status'],
                                  followRedirects=False), ensure_ascii=False, separators=(',', ':')).encode()
    else:
${evidence.replace(/^/gm,'    ')}`:evidence;
  return String.raw`import json
import os
import re
import secrets
from contextlib import closing
from http.client import HTTPConnection
from http.cookies import SimpleCookie

import gevent
from locust import events
from locust.clients import ResponseContextManager
from locust.contrib.fasthttp import FastResponse
from locust.exception import RescheduleTask, StopTest, StopUser

_STEPS = frozenset(${JSON.stringify(stepIds)})${grants?`
_REQUESTS = frozenset(${JSON.stringify(requestIds)})`:''}
_TIMEOUT = ${timeoutMs} / 1000
_PRIVATE = re.compile(r'password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|email|phone|(?:^|[-_ ])(?:auth|pwd|key|csrf|xsrf|jwt)(?:$|[-_ ])', re.I)
_environment = None
_STOP = object()


@events.init.add_listener
def _init(environment, **kwargs):
    global _environment
    _environment = environment


@events.request.add_listener
def _reported(response=None, **kwargs):
    # Both clients leave _entered true after __exit__. FastHttpUser reports
    # the wrapped response, which is also referenced by request_meta.
    if isinstance(response, (ResponseContextManager, FastResponse)):
        response._miniperf_reported = True


def _protect(response, body, token):
    # Keep headers on this worker and reject echoes in raw and decoded JSON.
    values = {token}
    content_type = None
    # A HEAD reply describes the resource a GET would return. Its type is not evidence.
    ${controls?"head = getattr(response.request, 'method', None) == 'HEAD' and not body":"head = False"}
    for source in (response, response.request):
        for name, value in source.headers.items():
            if source is response and name.lower() == 'content-type' and not head:
                if content_type is not None:
                    raise ValueError()
                content_type = value.split(';', 1)[0].strip().lower()
                if content_type != 'text/plain' and not re.fullmatch(r'application/(?:[\w.-]+\+)?json', content_type, re.ASCII):
                    raise ValueError()
            if not _PRIVATE.search(name):
                continue
            values.add(value)
            values.add(re.sub(r'^(?:bearer|basic)\s+', '', value, flags=re.I))
            if name.lower() in ('set-cookie', 'cookie'):
                fields = [value]
                if name.lower() == 'set-cookie':
                    raw_headers = getattr(getattr(source, 'raw', None), 'headers', None)
                    getlist = getattr(raw_headers, 'getlist', None)
                    if callable(getlist):
                        fields = getlist('Set-Cookie')
                        if not fields:
                            raise ValueError()
                    elif ',' in value:
                        # A joined field cannot be distinguished safely from Expires.
                        raise ValueError()
                for field in fields:
                    if name.lower() == 'set-cookie' and ',' in field.split(';', 1)[0]:
                        raise ValueError()
                    cookies = SimpleCookie(field)
                    if field and (not cookies or (name.lower() == 'set-cookie' and len(cookies) != 1)):
                        raise ValueError()
                    values.update(cookie.value for cookie in cookies.values())

    def inspect(item):
        if isinstance(item, str) and any(value and value in item for value in values):
            raise ValueError()
        if isinstance(item, list):
            for entry in item:
                inspect(entry)
        if isinstance(item, dict):
            for key, entry in item.items():
                inspect(key)
                inspect(entry)

    def invalid_constant(_):
        raise ValueError()

    inspect(body)
    ${controls?"if head:\n        return\n    ":''}if (content_type or '').endswith('json') or body.lstrip().startswith(('[', '{', '"')):
        inspect(json.loads(body, parse_constant=invalid_constant))


def _verdict(step_id, response, vu, iteration, scenario, action${grants?", request=None":""}):
    port = os.environ.get('MINIPERF_RUNTIME_PORT', '')
    token = os.environ.get('MINIPERF_RUNTIME_TOKEN', '')
    protocol = os.environ.get('MINIPERF_RUNTIME_PROTOCOL', '1')
    ${controls?"if protocol == '3':\n        protocol = '2'\n    ":''}if protocol not in ('1', '2'):
        raise ValueError()
    if (step_id not in ${grants?'(_REQUESTS if request is not None else _STEPS)':'_STEPS'} or not re.fullmatch(r'[1-9][0-9]{0,4}', port) or int(port) > 65535
            or not re.fullmatch(r'[A-Za-z0-9_-]{32,128}', token)
            or type(vu) is not int or not 1 <= vu <= 9007199254740991
            or type(iteration) is not int or not 0 <= iteration <= 9007199254740991
            or not re.fullmatch(r'[^\x00-\x1f\x7f]{1,128}', scenario) or len(scenario.encode('utf-16-le')) > 256):
        raise ValueError()
${payload}
    if len(payload) > 131072:
        raise ValueError()

    headers = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token}
    path = '/evaluate'
    if protocol == '2':
        path = ${grants?"'/v2/authorize' if request is not None else ":''}'/v2/evaluate'
        headers['X-MiniPerf-Attempt'] = secrets.token_hex(16)

    # A separate, single-use connection bypasses Locust metrics, cookies and proxies.
    # Bound total wait as well as socket inactivity. No redirects or retries.
    with gevent.Timeout(_TIMEOUT, TimeoutError()), closing(HTTPConnection('127.0.0.1', int(port), timeout=_TIMEOUT)) as conn:
        conn.request('POST', path, payload, headers)
        with conn.getresponse() as reply:
            if reply.status == 504:
                raise TimeoutError()
            if reply.status != 200:
                raise ValueError()
            if protocol == '2' and (reply.headers.defects or
                                    reply.headers.get_all('X-MiniPerf-Attempt') != [headers['X-MiniPerf-Attempt']]):
                raise ValueError()
            limit = 16384 if action else 256
            data = reply.read(limit + 1)
            if len(data) > limit or reply.length not in (0, None):
                raise ValueError()
            ${grants?`if request is not None:
                if data != b'{"outcome":"authorized"}':
                    raise ValueError()
                return True
            `:''}if data == b'{"outcome":"stop"}':
                return _STOP
            if action:
                # act, type and read accept only their own kind of answer.
                answer = json.loads(data.decode('utf-8'))
                keys = ['outcome', 'value'] if action == 'read' else ['outcome', 'method', 'url']
                if (list(answer) != keys or answer['outcome'] != ('value' if action == 'read' else 'request')
                        or not all(isinstance(answer[key], str) for key in keys)):
                    raise ValueError()
                return answer['value'] if action == 'read' else answer
            match = re.fullmatch(rb'\s*\{\s*"outcome"\s*:\s*"(pass|fail)"\s*\}\s*', data)
            if not match:
                raise ValueError()
            return match.group(1) == b'pass'


def evaluate(step_id, response, vu, iteration, scenario, action=None):
    """Call inside a with-block with catch_response=True. Failure ends the task."""
    entered = (getattr(response, '_entered', False) and getattr(response, '_catch_response', False)
               and not getattr(response.request_meta['response'], '_miniperf_reported', False))
    try:
        if not entered:
            raise ValueError()
        result = _verdict(step_id, response, vu, iteration, scenario, action)
    except Exception as error:
        # Never pass provider text, the token or native exception details to the report.
        message = 'MiniPerf runtime bridge timed out' if isinstance(error, TimeoutError) else 'MiniPerf runtime evaluation failed'
        if entered:
            response.failure(RuntimeError(message))
        if _environment is not None:
            _environment.process_exit_code = 1
            gevent.spawn(_environment.runner.quit)
        raise StopTest(message) from None
    if result is _STOP:
        # The host is stopping the run. Report this request and end this user.
        response.success()
        raise StopUser()
    if result is False:
        response.failure('MiniPerf runtime assertion failed')
        raise RescheduleTask()
    return result
`+(grants?authorizationSource:'')+(controls?controlSource:'');
}

const authorizationSource=String.raw`

def authorize(step, vu, iteration, scenario):
    try:
        _verdict(step['id'], None, vu, iteration, scenario, None, request=step)
    except Exception:
        if _environment is not None:
            _environment.process_exit_code = 1
            gevent.spawn(_environment.runner.quit)
        raise StopTest('MiniPerf request authorization failed') from None
`;

const controlSource=String.raw`

def _unique(pairs):
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError()
    return fields


def _frame(kind, labels=None, **fields):
    payload = json.dumps(dict(schemaVersion=3, kind=kind, **fields),
                         ensure_ascii=False, separators=(',', ':')).encode()
    if len(payload) > 131072:
        raise ValueError()
    port = int(os.environ['MINIPERF_RUNTIME_PORT'])
    headers = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + os.environ['MINIPERF_RUNTIME_TOKEN']}
    with gevent.Timeout(_TIMEOUT, TimeoutError()), closing(HTTPConnection('127.0.0.1', port, timeout=_TIMEOUT)) as conn:
        conn.request('POST', '/v3/control', payload, headers)
        with conn.getresponse() as reply:
            data = reply.read(8193)
            if reply.status != 200 or len(data) > 8192 or reply.length not in (0, None):
                raise ValueError()
    answer = json.loads(data.decode('utf-8'), object_pairs_hook=_unique)
    if type(answer.get('schemaVersion')) is not int or answer['schemaVersion'] != 3:
        raise ValueError()
    if kind != 'observation':
        if answer != {'schemaVersion': 3, 'kind': 'acknowledgement'}:
            raise ValueError()
        return
    value = answer['value']
    if (len(answer) != 4 or answer['kind'] != 'decision' or answer['observationId'] != fields['observationId']
            or (value not in labels if labels else type(value) is not bool)):
        raise ValueError()
    return value


def run_controls(items, user, iteration, send, root_scope=None):
    """Run one user iteration. The native send callback returns a consumed application response."""
    saved = {}

    def sequence(items, loop, scope):
        response = None
        for node in items:
            kind = node['kind']
            if kind == 'request':
                response = send(node, scope)
                if response is None:
                    raise ValueError()
            else:
                if kind == 'ifValue':
                    value = saved[node['variable']]
                    if type(value) is not (str if 'equals' in node else bool):
                        raise ValueError()
                    matched = value == node['equals'] if 'equals' in node else value
                    sequence(node['children'].get('then' if matched else 'else', []), loop, scope.copy())
                else:
                    visit(node, response, loop, scope)
                if kind != 'decide':
                    response = None

    def visit(node, response, loop, scope):
        kind, children = node['kind'], node['children']
        visit_id = secrets.token_hex(16)
        observation_id, body_count, skipped = None, 0, list(children)
        outcome = 'operational_failure'
        exhausted = False
        saved.pop(node.get('destination'), None)

        def body():
            nonlocal body_count, skipped
            skipped = []
            body_count += 1
            sequence(children.get('steps', children.get('do')), loop + [body_count], scope.copy())

        # The outer timer also bounds any nested timer, native request or interval.
        limit = node['timeoutMs'] / 1000 if 'timeoutMs' in node else None
        with gevent.Timeout(limit, TimeoutError()):
            try:
                # A refused or lost visit-start still gets a failure receipt that lists every skipped slot.
                _frame('visit-start', visitId=visit_id, nodeId=node['id'], path=node['path'],
                       user=user, iteration=iteration, loop=loop)
                for attempt in range(1, node.get('maxAttempts', 1) + 1):
                    if attempt > 1:
                        gevent.sleep(node['intervalMs'] / 1000)
                    if kind == 'until':
                        body()
                    if 'refresh' in node:
                        response = send(node, scope)
                    cached = '_cached_content' if isinstance(response, FastResponse) else '_content'
                    raw = getattr(response, cached, None)
                    if not 100 <= response.status_code <= 599 or not isinstance(raw, bytes) or len(raw) > 32768:
                        raise ValueError()
                    text = raw.decode('utf-8')
                    _protect(response, text, os.environ['MINIPERF_RUNTIME_TOKEN'])
                    observation_id = secrets.token_hex(16)
                    value = _frame('observation', labels=node.get('labels'), visitId=visit_id,
                                   observationId=observation_id, attempt=attempt,
                                   evidence={'status': response.status_code, 'body': text})
                    _frame('acknowledgement', visitId=visit_id, observationId=observation_id)
                    if kind == 'decide':
                        saved[node['destination']] = value
                    elif kind in ('if', 'switch'):
                        key = 'cases.' + value if kind == 'switch' else ('then' if value else 'else')
                        skipped = [slot for slot in children if slot != key]
                        sequence(children.get(key, []), loop, scope.copy())
                    elif kind == 'while':
                        if value:
                            body()
                            continue
                        if not body_count:
                            skipped = list(children)
                    elif kind in ('waitFor', 'until'):
                        if not value:
                            continue
                    else:
                        raise ValueError()
                    outcome = 'passed'
                    return
                exhausted = True
                raise ValueError('MiniPerf control attempts exhausted')
            finally:
                _frame('terminal', visitId=visit_id, observationId=observation_id, outcome=outcome,
                       bodyCount=body_count, skippedSlots=skipped, **({'exhausted': True} if exhausted else {}))

    try:
        port = os.environ.get('MINIPERF_RUNTIME_PORT', '')
        if (os.environ.get('MINIPERF_RUNTIME_PROTOCOL') != '3'
                or not re.fullmatch(r'[1-9][0-9]{0,4}', port) or int(port) > 65535
                or not re.fullmatch(r'[A-Za-z0-9_-]{32,128}', os.environ.get('MINIPERF_RUNTIME_TOKEN', ''))
                or any(type(n) is not int or not 1 <= n <= 9007199254740991 for n in (user, iteration))):
            raise ValueError()
        _frame('handshake', capability='aiControlV1')
        sequence(items, [], root_scope if root_scope is not None else {})
    except Exception:
        if _environment is not None:
            _environment.process_exit_code = 1
            gevent.spawn(_environment.runner.quit)
        raise StopTest('MiniPerf runtime control failed') from None
`;
