# Selenium browser controls

Generate a Node module for a reviewed MiniPerf browser journey. The module negotiates `aiControlV1` with the local v3 host before it starts ChromeDriver. ChromeDriver handles navigation, clicks, tabs, frames and screenshots. The shared Node helper handles decision receipts and bounded loops.

## Generate a module

From the repository root, use Node 22.22.0 with a compatible MiniPerf build. This example writes a script for a single wait. The launcher must authorize and register the same control and origin before execution.

```js
import {writeFile} from 'node:fs/promises';
import {seleniumRuntimePlugin} from './selenium/ai-runtime/plugin.ts';
import {nodeControlPlugin} from './playwright/ai-runtime/plugin.ts';

const origin='https://shop.example';
const steps=[
  {kind:'go',url:origin+'/'},
  {kind:'waitFor',node:{id:'stock',path:'steps[1]',maxAttempts:2,timeoutMs:10000,intervalMs:1000},steps:[]}
];
const runtimeModule='./journey/browser-control-selenium.js';
await writeFile('stock.mjs',seleniumRuntimePlugin(steps,{origin,runtimeModule},nodeControlPlugin()));
```

Supply the trusted MiniPerf driver module and its sibling runtime files. Keep the question, permissions, credential values and budget in the host. The launcher sets `MINIPERF_RUNTIME_PORT`, `MINIPERF_RUNTIME_TOKEN` and `MINIPERF_RUNTIME_PROTOCOL=3`, and passes a JSON array of strings to mask on descriptor 3. Use `[]` when no additional strings need masking. Supply positive `user` and `iteration` numbers in the generator options for other visits. Both default to 1.

Each check sends fresh masked evidence. Return to the top frame before asking a question. Rejected acknowledgements, unexpected windows, changed evidence and exhausted bounds stop the journey. A false answer is a valid result.

## Verify

Run the offline generator checks and package the source with Docker from the repository root.

```sh
selenium/ai-runtime/build.sh out
```

For the native test, build a matching MiniPerf checkout, put Chrome and a compatible `chromedriver` on PATH and run the following command. Set `MINIPERF_TEST_CHROME` to the Chrome executable if it lives outside the default installation path.

```sh
selenium/ai-runtime/test.sh ../miniperf
```

The native tests use a loopback host with scripted answers and real Chrome sessions. They check selected effects, masked evidence, loop visits, failed acknowledgements and cancellation. They do not contact a model provider.
