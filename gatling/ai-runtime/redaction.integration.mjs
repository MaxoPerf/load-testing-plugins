import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {mkdtemp, readdir, rm, writeFile} from 'node:fs/promises';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {delimiter, join} from 'node:path';
import {test} from 'node:test';
import {promisify} from 'node:util';
import {gatlingRuntimePlugin} from './plugin.ts';

// Run with MINIPERF_GATLING_MAVEN_REPOSITORY pointing to the Gatling 3.13 jars.
test('control marks each observation only when its own evidence was masked', async t => {
  const fixtures = [
    ['[{"password":null},{"public":"yes"}]', '[{},{"public":"yes"}]', '1'],
    ['  { "public" : "yes" } ', '{"public":"yes"}', undefined],
    ['contact test@example.org', 'contact [REDACTED]', '1'],
    ['literal [REDACTED]', 'literal [REDACTED]', undefined],
  ];
  const frames = [];
  const server = createServer(async (req, res) => {
    if (req.url !== '/v3/control') {
      res.writeHead(200, {'Content-Type':'text/plain'}).end(fixtures[Number(req.url.slice(1))][0]);
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const frame = JSON.parse(Buffer.concat(chunks).toString());
    frames.push({frame, marker:req.headers['x-miniperf-redacted']});
    const result = frame.kind === 'observation'
      ? {kind:'decision', observationId:frame.observationId, value:true}
      : {kind:'acknowledgement'};
    res.end(JSON.stringify({schemaVersion:3, ...result}));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => server.close(resolve)));
  const port = server.address().port;
  const dir = await mkdtemp(join(tmpdir(), 'gatling-marker-'));
  t.after(() => rm(dir, {recursive:true, force:true}));
  await writeFile(join(dir, 'MiniPerfRuntime.java'), gatlingRuntimePlugin([], 10000, {}, true));
  await writeFile(join(dir, 'MarkerSimulation.java'), `
import static io.gatling.javaapi.core.CoreDsl.*;
import static io.gatling.javaapi.http.HttpDsl.*;
import io.gatling.javaapi.core.*;
public class MarkerSimulation extends Simulation {{
  ChainBuilder flow = exec(MiniPerfRuntime::reset)
      .exec(s -> s.set("iteration",0).set("__miniperf_control_user",1L))
      .exec(MiniPerfRuntime.handshake());
  for (int i = 0; i < ${fixtures.length}; i++) {
    flow = flow.exec(MiniPerfRuntime.capture(http("response").get("http://127.0.0.1:${port}/"+i)))
        .exec(MiniPerfRuntime.begin("node","path",0,""))
        .exec(MiniPerfRuntime.observe(""))
        .exec(MiniPerfRuntime.end("decide","",""));
  }
  setUp(scenario("marker").exec(flow).injectOpen(atOnceUsers(1))).protocols(http.disableWarmUp());
}}
`);
  const repo = process.env.MINIPERF_GATLING_MAVEN_REPOSITORY;
  assert.ok(repo, 'Set MINIPERF_GATLING_MAVEN_REPOSITORY to the Gatling 3.13 jar repository');
  const jars = (await readdir(repo, {recursive:true})).filter(name => name.endsWith('.jar'))
    .map(name => join(repo, name)).join(delimiter);
  const run = (command, args) => promisify(execFile)(command, args, {cwd:dir, timeout:30000,
    env:{...process.env, MINIPERF_RUNTIME_PORT:String(port), MINIPERF_RUNTIME_PROTOCOL:'3',
      MINIPERF_RUNTIME_TOKEN:randomBytes(32).toString('hex')}});
  await run('javac', ['--release','11','-proc:none','-cp',jars,'MarkerSimulation.java','MiniPerfRuntime.java']);
  await run('java', ['-XX:ActiveProcessorCount=2','-Dgatling.data.enableAnalytics=false',
    '--add-opens=java.base/java.lang=ALL-UNNAMED','-cp',dir+delimiter+jars,'io.gatling.app.Gatling',
    '-s','MarkerSimulation','-nr','-rf',dir]);
  assert.deepEqual(frames.filter(({frame}) => frame.kind === 'observation')
    .map(({frame,marker}) => [frame.evidence,marker]),
    fixtures.map(([,body,marker]) => [{status:200,body},marker]));
  for (const {frame,marker} of frames) {
    if (frame.kind !== 'observation') assert.equal(marker, undefined, frame.kind);
  }
});
