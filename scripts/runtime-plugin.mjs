import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
const [mode, engine, file] = process.argv.slice(2);
const mod = await import('../' + engine + '/ai-runtime/plugin.ts');
const generate = mod[engine + 'RuntimePlugin'];
for (const ids of [[], [''], ['bad name'], ['a', 'a'], ['x'.repeat(129)], [1]]) {
  assert.throws(() => generate(ids, 1000));
}
for (const ms of [0, -1, 120001, 1.5, '100']) assert.throws(() => generate(['delivery'], ms));
const source = generate(['delivery'], 10000);
for (const term of ['MINIPERF_RUNTIME_PORT', 'MINIPERF_RUNTIME_TOKEN', '127.0.0.1', '/evaluate']) {
  assert.ok(source.includes(term), term);
}
assert.equal(source, generate(['delivery'], 10000));
assert.notEqual(source, generate(['delivery', 'again'], 10000));
assert.notEqual(source, generate(['delivery'], 10001));
if (mode === 'build') writeFileSync('/work/' + file, source);
console.log(engine, file, 'generator checks passed');
