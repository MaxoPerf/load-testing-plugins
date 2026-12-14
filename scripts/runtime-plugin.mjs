import {runInNewContext} from 'node:vm';
import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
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
      exec: { test: { options: {} } }, check: () => false,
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
    for (const [body, key] of [['{"0":"not an array"}',0],['["bad"]','0'],['["bad"]',-1],['["bad"]',1]]) {
      assert.throws(() => factory().extract({url,body}, {item:[key]}));
    }
  }
  assert.ok(source.length > 200);
  assert.doesNotMatch(source, /MINIPERF_RUNTIME|\/evaluate/);
  assert.match(source, engine === 'locust' ? /def extract\(response, specs, variables\)/ : /[Cc]orrelation/);
} else {
  const generate = mod[engine + 'RuntimePlugin'];
  for (const ids of [[], [''], ['bad name'], ['a', 'a'], ['x'.repeat(129)], [1]]) {
    assert.throws(() => generate(ids, 1000));
  }
  for (const ms of [0, -1, 120001, 1.5, '100']) assert.throws(() => generate(['delivery'], ms));
  source = generate(['delivery'], 10000);
  for (const term of ['MINIPERF_RUNTIME_PORT', 'MINIPERF_RUNTIME_TOKEN', '127.0.0.1', '/evaluate']) {
    assert.ok(source.includes(term), term);
  }
  assert.equal(source, generate(['delivery'], 10000));
  assert.notEqual(source, generate(['delivery', 'again'], 10000));
  assert.notEqual(source, generate(['delivery'], 10001));
}
if (mode === 'build') writeFileSync('/work/' + file, source);
console.log(engine, file, 'generator checks passed');
