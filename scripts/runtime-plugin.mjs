import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
const [mode, engine, file, , feature] = process.argv.slice(2);
const mod = await import('../' + engine + '/' + feature + '/plugin.ts');
let source;
if (feature === 'correlation') {
  const generate = mod[engine + 'CorrelationPlugin'];
  source = generate();
  assert.equal(source, generate());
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
