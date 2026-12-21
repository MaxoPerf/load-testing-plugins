import {randomBytes} from 'node:crypto';
import {runInNewContext} from 'node:vm';
import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';

// RE2 (which k6 falls back to) rejects a repeat count above 1000.
function repeatAbove1000(text) {
  for (const [, low, high] of text.matchAll(/\{(\d+)(?:,(\d*))?\}/g)) if (+low > 1000 || +high > 1000) return true;
  return false;
}

const [mode, engine, file, , feature] = process.argv.slice(2);
const mod = await import('../' + engine + '/' + feature + '/plugin.ts');
let source;
if (feature === 'correlation') {
  const generate = mod[engine + 'CorrelationPlugin'];
  source = generate();
  assert.equal(source, generate());
  if (engine === 'k6') {
    // Exercise the generated helper with a recording transport inside the offline build.
    const calls = [];
    const factory = runInNewContext(source.replace(/^import .*;$/gm, '').replace('export function', 'function')
      + '\ncreateCorrelation', {
      http: { request: (...args) => calls.push(args) },
      exec: { test: { options: {} } }, check: () => false, Date: { now: () => globalThis.__clock ?? 0 },
      fail: () => { throw Error('Rejected request'); },
    });
    const values = factory();
    const url = 'https://example.test/books';
    const params = { tags: { name: 'book' }, headers: { 'Content-Type': 'application/json' } };
    values.extract({url, body: '{"id":"a + b"}'}, { item: ['id'] });
    const body = JSON.stringify({quantity: 2});
    values.request('POST', url, {id: 'item'}, params, body);
    assert.deepEqual(calls[0].slice(0, 3), ['POST', url+'?id=a%20%2B%20b', body]);
    assert.equal(calls[0][3].headers, params.headers);
    assert.equal(calls[0][3].redirects, 0);
    values.request('GET', url, null, params);
    assert.equal(calls[1][2], null);
    assert.throws(() => values.request('POST', url+'#fragment', {id: 'item'}, params, body));
    assert.equal(calls.length, 2);
    const indexed = factory();
    indexed.extract({url, body: '[{"items":[{"id":"first"},{"id":"second"}]}]'}, { item: [0,'items',1,'id'] });
    indexed.request('GET', url, {id:'item'}, params);
    assert.equal(calls[2][1], url+'?id=second');
    const rule = { order: {header:'x-order-id'} };
    const mixed = factory();
    mixed.extract({url, headers:{'X-Order-ID':'a+&'}, body:'{"item":"b"}'}, {...rule, item:['item']});
    mixed.request('GET', url, {ref:'order',line:'item'}, params);
    assert.equal(calls[3][1], url+'?ref=a%2B%26&line=b');
    for (const value of ['', 'a,b', 'a b', 'a'.repeat(4097)]) {
      const current = factory();
      assert.throws(() => current.extract({url,headers:{'X-Order-Id':value}},rule));
      assert.throws(() => current.request('GET',url,{ref:'order'},params));
    }
    assert.equal(calls.length, 4);
    const redirect = factory();
    const selector = {order:{location:'orderId'}};
    redirect.extract({url,headers:{Location:'/done?orderId=A%2B%26%3D+%25'}},selector);
    redirect.request('GET',url,{ref:'order'},params);
    assert.equal(calls[4][1],url+'?ref=A%2B%26%3D%20%25');
    for (const location of ['//example.test/?orderId=A','/done?orderId=A&ORDERID=B',
      '/done?orderId=%GG','/done?orderId=%FF','https://other.invalid/?orderId=A']) {
      assert.throws(() => factory().extract({url,headers:{location}},selector));
    }
    assert.equal(calls.length,5);
    for(const [kind,type,input] of [
      ['form','application/x-www-form-urlencoded','id=A%2B%26%3D+%25&sku=red'],
      ['text','text/plain; charset=utf-8','id=A+&= %\r\nsku=red\n'],
    ]){
      const response={url,headers:{'Content-Type':type},body:input};
      const selectors={order:{[kind]:'id'}};
      const current=factory();
      current.extract(response,selectors);
      current.request('GET',url,{ref:'order'},params);
      assert.equal(calls.at(-1)[1],url+'?ref=A%2B%26%3D%20%25');
      assert.throws(()=>factory().extract({...response,headers:{}},selectors));
      assert.throws(()=>factory().extract({...response,body:input+(kind==='text'?'ID=x':'&ID=x')},selectors));
    }
    assert.equal(calls.length,7);
    checkBodySelectors(factory, url, params, calls);
    checkExpiry(factory, url, params, calls);
    checkHostileHtml(factory, url);
    for (const [body, key] of [['{"0":"not an array"}',0],['["bad"]','0'],['["bad"]',-1],['["bad"]',1]]) {
      assert.throws(() => factory().extract({url,body}, {item:[key]}));
    }
    // A repeated producer replaces its capture, so the second pass of a loop body queries its own ID.
    const again = factory();
    for (const id of ['one', 'two']) {
      again.extract({url, body: JSON.stringify({id})}, {item: ['id']});
      again.request('GET', url, {id: 'item'}, params);
      assert.equal(calls.at(-1)[1], url + '?id=' + id);
    }
    // A failed repeat leaves no value from the previous pass. A fork never leaks into its parent.
    assert.throws(() => again.extract({url, body: '{}'}, {item: ['id']}));
    assert.throws(() => again.request('GET', url, {id: 'item'}, params));
    const parent = factory();
    parent.extract({url, body: '{"id":"outer"}'}, {item: ['id']});
    const child = parent.fork();
    child.extract({url, body: '{"id":"inner"}'}, {item: ['id'], other: ['id']});
    child.request('GET', url, {id: 'item', o: 'other'}, params);
    assert.equal(calls.at(-1)[1], url + '?id=inner&o=inner');
    parent.request('GET', url, {id: 'item'}, params);
    assert.equal(calls.at(-1)[1], url + '?id=outer');
    assert.throws(() => parent.request('GET', url, {o: 'other'}, params));
  }
  if (engine === 'locust') {
    // Run the generated module against a stub of Locust's exception module.
    const python = `import sys, types
exc = types.ModuleType('locust.exception'); exc.RescheduleTask = type('RescheduleTask', (Exception,), {})
sys.modules['locust'] = types.ModuleType('locust'); sys.modules['locust.exception'] = exc
ns = {}; exec(${JSON.stringify(source)}, ns)
class Response:
    url = 'https://example.test/books'; headers = {}
    def __init__(self, body): self.content = body
    def failure(self, message): pass
variables = {}
for value in (b'{"id":"one"}', b'{"id":"two"}'):
    ns['extract'](Response(value), {'item': ['id']}, variables)
    assert ns['query']({'id': 'item'}, variables) == {'id': value[7:10].decode()}
try: ns['extract'](Response(b'{}'), {'item': ['id']}, variables)
except exc.RescheduleTask: pass
else: raise AssertionError('missing id accepted')
assert variables == {}
`;
    // The slim Node image lacks Python: the wrapper pipes this script into a Python container.
    if (process.argv.includes('--emit-python')) { process.stdout.write(python); process.exit(0); }
  }
  if (engine === 'jmeter') {
    // A loop controller re-runs the extractor inside one iteration. It must replace its own
    // previous values, even when the status check skips this pass, and never reject the rerun.
    assert.ok(source.indexOf("vars.remove(previous)") >= 0 && source.indexOf("vars.remove(previous)") < source.indexOf('getAssertionResults()'));
    assert.doesNotMatch(source, /if \(!names\.add\(key\)\)/);
  }
  // k6's JavaScript engine rejects some RegExp flags at load time, which aborts every script that imports the module.
  if (engine === 'k6') assert.doesNotMatch(source, /\/[dgimsu]*y[dgimsuy]*(?=[;,).\s])/, 'sticky regular expression');
  // k6 compiles regular expressions with RE2 when its engine cannot, and RE2 rejects repeat counts above 1000.
  if (engine === 'k6') {
    // The guard itself must catch every spelling of an oversized repeat: {n}, {n,}, {n,m}.
    for (const bad of ['/a{1001}/', '/a{1001,}/', '/a{2,5000}/', '/a{1001,2000}/']) assert.ok(repeatAbove1000(bad), bad);
    for (const good of ['/a{1000}/', '/a{0,1000}/', '/a{1000,}/', '/a{4,}/', '/a{3}/', '{ 5000 }']) assert.ok(!repeatAbove1000(good), good);
    assert.ok(!repeatAbove1000(source), 'regular expression repeat count above 1000');
  }
  assert.ok(source.length > 200);
  assert.doesNotMatch(source, /MINIPERF_RUNTIME|\/evaluate/);
  assert.match(source, engine === 'locust' ? /def extract\(response, specs, variables(?:, ttl=None)?\)/ : /[Cc]orrelation/);
} else {
  const generate = mod[engine + 'RuntimePlugin'];
  for (const ids of [[], [''], ['bad name'], ['a', 'a'], ['x'.repeat(129)], [1]]) {
    assert.throws(() => generate(ids, 1000));
  }
  for (const ms of [0, -1, 120001, 1.5, '100']) assert.throws(() => generate(['delivery'], ms));
  source = generate(['delivery'], 10000);
  for (const term of ['MINIPERF_RUNTIME_PORT', 'MINIPERF_RUNTIME_TOKEN', 'MINIPERF_RUNTIME_PROTOCOL',
    '127.0.0.1', '/v2/evaluate']) {
    assert.ok(source.includes(term), term);
  }
  assert.ok(/['"]\/evaluate['"]/.test(source), 'missing legacy endpoint');
  assert.ok(/x-miniperf-attempt/i.test(source), 'missing attempt header');
  if (engine === 'k6') checkRuntimeProtocol(source);
  else if (engine === 'locust') {
    assert.ok(source.includes('secrets.token_hex(16)'));
    assert.ok(source.includes('.get_all('), 'inspect all echoes');
  } else {
    assert.ok(source.includes('SecureRandom') && source.includes('new byte[16]') && source.includes('.nextBytes('));
    assert.ok(source.includes('.allValues('), 'inspect all echoes');
  }
  assert.equal(source, generate(['delivery'], 10000));
  assert.notEqual(source, generate(['delivery', 'again'], 10000));
  assert.notEqual(source, generate(['delivery'], 10001));
}
if (mode === 'build') writeFileSync('/work/' + file, source);
console.log(engine, file, 'generator checks passed');

// Run the generated k6 helper offline. Check transport behaviour outside the
// plugin's catch block and keep attempt values out of assertion diagnostics.
function checkRuntimeProtocol(source) {
  const env = {MINIPERF_RUNTIME_PORT:'3456', MINIPERF_RUNTIME_TOKEN:'a'.repeat(43)};
  const options = {};
  const endpoint = 'http://127.0.0.1:3456';
  const attempts = new Set();
  const calls = [];
  let reply;
  const http = {
    CookieJar: class {},
    post(url, payload, {headers}) {
      const attempt = headers['X-MiniPerf-Attempt'];
      calls.push({url, payload, hasAttempt: Object.hasOwn(headers, 'X-MiniPerf-Attempt')});
      if (attempt !== undefined) attempts.add(attempt);
      return {status:200, body:'{"outcome":"pass"}', ...reply?.(attempt)};
    }
  };
  const abort = () => { throw Error('Rejected runtime check'); };
  const runtime = runInNewContext(source.replace(/^import .*;$/gm, '').replace(/^export /gm, '')
    + '\n({evaluate, runtimeThresholds})', {
    __ENV:env, http, crypto:{randomBytes}, exec:{test:{options,abort}, vu:{idInTest:1}},
    check:(value, checks) => Object.values(checks).every(check => check(value)),
    fail:() => { throw Error('Negative verdict'); },
  });
  options.thresholds = runtime.runtimeThresholds;
  const run = () => runtime.evaluate('delivery', {
    status:200, body:'available', headers:{}, request:{headers:{}}
  }, 0, 'books');
  run();
  env.MINIPERF_RUNTIME_PROTOCOL = '1';
  run();
  assert.equal(calls.length, 2);
  assert.equal(calls[0].url, endpoint+'/evaluate');
  assert.equal(calls[0].hasAttempt, false);
  assert.ok(calls[0].payload === calls[1].payload);
  assert.equal(calls[1].url, endpoint+'/evaluate');
  assert.equal(calls[1].hasAttempt, false);
  for (const version of ['', '0', '3', '02', ' 2']) {
    env.MINIPERF_RUNTIME_PROTOCOL = version;
    assert.throws(run);
  }
  assert.equal(calls.length, 2);
  env.MINIPERF_RUNTIME_PROTOCOL = '2';
  const echo = value => ({headers:{'X-Miniperf-Attempt':value}});
  reply = echo;
  run();
  run();
  const invalid = [
    () => ({headers:{}}),
    value => echo((value[0] === '0' ? '1' : '0') + value.slice(1)),
    value => echo(value+','+value),
    value => ({headers:{'X-MiniPerf-Attempt':value, 'x-miniperf-attempt':value}}),
    value => ({...echo(value), body:'{"outcome":"fail","outcome":"pass"}'}),
  ];
  for (const respond of invalid) {
    reply = respond;
    assert.throws(run, /Rejected runtime check/);
  }
  reply = value => ({...echo(value), body:'{"outcome":"fail"}'});
  assert.throws(run, /Negative verdict/);
  assert.equal(calls.length, 5 + invalid.length);
  assert.equal(attempts.size, 3 + invalid.length);
  for (const attempt of attempts) assert.ok(typeof attempt==='string' && /^[a-f0-9]{32}$/.test(attempt));
  for (const call of calls.slice(2)) {
    assert.ok(call.url === endpoint+'/v2/evaluate');
    assert.ok(call.payload === calls[0].payload);
    assert.equal(call.hasAttempt, true);
  }
}

// Cookie, XML and HTML selectors: one match, byte-exact encoding on reuse, every
// ambiguity or unknown construct rejected before a request can be built.
function checkBodySelectors(factory, url, params, calls) {
  const reuse = (response, selector) => {
    const current = factory();
    current.extract({url, ...response}, {order: selector});
    current.request('GET', url, {ref: 'order'}, params);
    return calls.at(-1)[1];
  };
  const reject = (response, selector) => {
    const before = calls.length;
    assert.throws(() => factory().extract({url, ...response}, {order: selector}), undefined, JSON.stringify([selector, String(response.body).slice(0, 48)]));
    assert.equal(calls.length, before);
  };
  const xml = {headers: {'Content-Type': 'application/xml; charset=utf-8'}};
  const html = {headers: {'Content-Type': 'text/html'}};
  assert.equal(reuse({cookies: {sid: [{value: 'A%2B1'}]}}, {setCookie: 'sid'}), url + '?ref=A%252B1');
  for (const cookies of [{}, {sid: []}, {sid: [{value: 'a'}, {value: 'b'}]}, {sid: [{value: ''}]}, {sid: [{value: 'a;b'}]}, {other: [{value: 'a'}]}]) {
    reject({cookies}, {setCookie: 'sid'});
  }
  reject({}, {setCookie: 'sid'});
  reject({cookies: {sid: [{value: 'a'}]}}, {setCookie: 'bad name'});
  const doc = '<?xml version="1.0"?><!-- c --><o id="A&amp;1"><a><id>x &lt; y</id></a><n/></o>';
  assert.equal(reuse({...xml, body: doc}, {xml: '/o/a/id'}), url + '?ref=x%20%3C%20y');
  assert.equal(reuse({...xml, body: doc}, {xml: '/o/@id'}), url + '?ref=A%261');
  assert.equal(reuse({headers: {'Content-Type': 'text/xml'}, body: doc}, {xml: '/o/a/id'}), url + '?ref=x%20%3C%20y');
  for (const [body, path] of [
    [doc, '/o/missing'], [doc, '/o/n'], [doc, '/o/a'], [doc, '/o/@none'], [doc, '//id'], [doc, '/o/a/id[1]'],
    [doc, '/ns:o'], [doc, '/o/a/id/@x'], [doc, '/o/a/*'],
    ['<o><i>1</i><i>2</i></o>', '/o/i'],
    ['<!DOCTYPE o [<!ENTITY e "x">]><o><i>&e;</i></o>', '/o/i'],
    ['<o><i><![CDATA[1]]></i></o>', '/o/i'],
    ['<o xmlns:p="u"><p:i>1</p:i></o>', '/o/i'],
    ['<o><i>1</o></i>', '/o/i'], ['<o><i>1</i>', '/o/i'], ['<o><i>1</i></o><p/>', '/o/i'],
    ['<o a="1" a="2"><i>1</i></o>', '/o/@a'], ['<o><i>&#49;</i></o>', '/o/i'], ['<o><i>&bad;</i></o>', '/o/i'],
    ['<o><i>1<j/></i></o>', '/o/i'], ['<o>x<i>1</i></o>', '/o'], ['x<o><i>1</i></o>', '/o/i'],
    ['<o><i>' + 'a'.repeat(4097) + '</i></o>', '/o/i'],
  ]) reject({...xml, body}, {xml: path});
  reject({headers: {'Content-Type': 'text/plain'}, body: doc}, {xml: '/o/a/id'});
  reject({...xml}, {xml: '/o/a/id'});
  const page = '<form><input type="hidden" name="csrf" value="t&amp;1"><input name=\'other\' value="z"></form><!-- <input name="csrf" value="old"> -->';
  assert.equal(reuse({...html, body: page}, {html: 'csrf'}), url + '?ref=t%261');
  for (const body of [
    page + '<INPUT NAME="csrf" VALUE="2">', '<input name="csrf">', '<input name="x" value="1">',
    '<input name="csrf" value="1" value="2">', '<input name="csrf" value="">', '<!-- <input name="csrf" value="1">',
    '<input name="csrf" value="&bad;">',
  ]) reject({...html, body}, {html: 'csrf'});
  reject({headers: {'Content-Type': 'text/plain'}, body: page}, {html: 'csrf'});
  reject({...html, body: page}, {html: '1bad'});
  // Unknown selector kinds and mixed or empty rules fail closed.
  reject({...html, body: page}, {css: 'input'});
  reject({...html, body: page}, {html: 'csrf', setCookie: 'x'});
}

// A value with a ttl is sent until its deadline and never after it. Users never share bindings.
function checkExpiry(factory, url, params, calls) {
  const clock = value => { globalThis.__clock = value; };
  const header = {'X-Order-Id': 'A1'};
  const rule = {order: {header: 'x-order-id'}};
  clock(1000);
  const current = factory();
  current.extract({url, headers: header}, rule, {order: 500});
  clock(1500);
  current.request('GET', url, {ref: 'order'}, params);
  assert.equal(calls.at(-1)[1], url + '?ref=A1');
  assert.equal(current.is('order', 'A1'), true);
  const sent = calls.length;
  clock(1501);
  assert.equal(current.is('order', 'A1'), false);
  assert.throws(() => current.request('GET', url, {ref: 'order'}, params));
  assert.equal(calls.length, sent);
  // Without a ttl a value lives for the iteration.
  clock(0);
  const plain = factory();
  plain.extract({url, headers: header}, rule);
  clock(3600000 * 5);
  plain.request('GET', url, {ref: 'order'}, params);
  assert.equal(calls.length, sent + 1);
  clock(0);
  for (const ttl of [{order: 0}, {order: -1}, {order: 1.5}, {order: '5'}, {order: 3600001}, {other: 5}, [], null]) {
    assert.throws(() => factory().extract({url, headers: header}, rule, ttl));
  }
  // Four users with different values never read each other's binding.
  const users = [1, 2, 3, 4].map(n => { const user = factory(); user.extract({url, headers: {'X-Order-Id': 'U' + n}}, rule, {order: 100}); return user; });
  users.forEach((user, i) => { user.request('GET', url, {ref: 'order'}, params); assert.equal(calls.at(-1)[1], url + '?ref=U' + (i + 1)); });
  delete globalThis.__clock;
}

// Hostile 32 KiB bodies must be rejected or read in linear time, never backtrack.
function checkHostileHtml(factory, url) {
  const html = {'Content-Type': 'text/html'};
  const bodies = ['<input "'.repeat(4096), '<input '.repeat(4096), '<input ' + 'a'.repeat(32000), '<!--'.repeat(8192),
    '<input a=b '.repeat(2900), '<input name="x" ' + 'a '.repeat(15000), '<input ' + 'a-'.repeat(15000)];
  for (const body of bodies) {
    const started = process.hrtime.bigint();
    assert.throws(() => factory().extract({url, headers: html, body: body.slice(0, 32768)}, {order: {html: 'x'}}));
    const ms = Number(process.hrtime.bigint() - started) / 1e6;
    assert.ok(ms < 100, 'hostile html took ' + ms + ' ms: ' + body.slice(0, 20));
  }
}
