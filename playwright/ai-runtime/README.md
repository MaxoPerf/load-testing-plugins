# Playwright browser controls

Generate a Node module from a reviewed MiniPerf browser journey. The module checks the local host’s [v3 decision contract](../../specs/ai-runtime.md#run-a-version-3-decision) before launching Chromium. Playwright performs the authored navigation and clicks. The host holds the questions, provider credentials and grants.

## Generate a module

Use Node.js 22.22.0 and a compatible MiniPerf build. This example writes a script that clicks Buy when the host confirms stock. A negative decision skips the click.

```js
import {writeFile} from 'node:fs/promises';
import {playwrightRuntimePlugin} from './playwright/ai-runtime/plugin.ts';

const origin='https://shop.example';
const steps=[
  {kind:'go',url:origin+'/'},
  {kind:'if',node:{id:'stock',path:'steps[1]',children:['then']},
   then:[{kind:'click',selector:'#buy'}],else:[],hasElse:false},
];
const script=playwrightRuntimePlugin(steps,{
  origin,runtimeModule:'./journey/runtime.js',playwrightModule:'playwright-core',
});
await writeFile('stock.mjs',script);
```

Use the reviewed, normalized tree from the same MiniPerf build that runs the script. Keep the compiled journey modules together. The launcher supplies the installed Playwright module, sets `MINIPERF_RUNTIME_PROTOCOL=3`, `MINIPERF_RUNTIME_PORT` and `MINIPERF_RUNTIME_TOKEN`, and passes a JSON array of strings to mask on file descriptor 3. Use `[]` when no additional strings need masking. Supply positive `user` and `iteration` options for other visits. Each defaults to 1.

Each observation uses a fresh masked viewport with synchronized element evidence. Chromium isolates masking values from the page. Return to the top frame before asking a question. The script stops on unexpected navigation, evidence changes, unknown labels, unconfirmed receipts, timeouts and exhausted bounds. The launcher must authorize scripts explicitly before exporting an authored `scriptEval` action.

Launchers that collect action timings can set `MINIPERF_RUNTIME_SAMPLES=1` and read JSON lines from file descriptor 4. Each line contains `timestampMs`, `elapsedMs`, `passed` and an action name in `label`. The timer covers the native action. It excludes host calls, model evaluation and skipped actions.

## Verify

Build the source archive and run the offline generator checks with Docker.

```sh
playwright/ai-runtime/build.sh out
```

With a matching built MiniPerf checkout and Google Chrome, run the real browser tests. Set `MINIPERF_TEST_CHROME` if Chrome is outside the default installation path.

```sh
playwright/ai-runtime/test.sh ../miniperf
```

The tests use a local shop and scripted decisions. They check real page effects, masked evidence, nested visits, exhaustion, cancellation and rejected receipts. They do not contact a model provider.

A launcher that owns the browser and independently verifies its page can set `hostCapture: true` and supply the private CDP endpoint in `MINIPERF_CONTROL_BROWSER_WS`. The generated adapter connects after its host handshake, executes the actions through Playwright, and sends a capture reference for each observation. The host captures and confirms the same page before acknowledging the decision.
