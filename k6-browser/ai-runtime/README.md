# k6 browser control runtime

`plugin.ts` emits a k6 browser program for an already reviewed control tree. The caller supplies the approved origin and the MiniPerf page snapshot function.

Use the default `host` capture mode with a dedicated Chrome instance. Each generated
script runs one user iteration. The launcher binds the observation to that iteration
through `K6_BROWSER_WS_URL`. k6 drives the application. The local host independently
captures and masks evidence and checks that the same page and targets are still
present before and after confirmation. The script sends only `{kind: "capture"}`
as evidence. A failed v3 `aiControlV1` handshake prevents initial navigation.

Supply an empty JSON array through an anonymous, seekable file descriptor 3.
Nonempty sensitive values are rejected. Keep the loopback host port
(`MINIPERF_RUNTIME_PORT`) and per-run bearer (`MINIPERF_RUNTIME_TOKEN`) outside
the script and logs. Use `k6 run` only. Archiving can retain files opened at startup.

Count browser request timings separately. Raw k6 process metrics also include
the loopback host calls tagged `miniperf_internal=runtime`.

Only use `page` capture mode for isolated tests with synthetic data. Page scripts
can falsify masking geometry. This mode sends `maskBounds` to the host, which must
mask the PNG and remove the bounds before provider dispatch. The browser adapter
rejects popups, custom elements, shadow roots and top-layer content. It does
not support authored tab or frame switching.

## Generate from a reviewed tree

With Node 22.22.0 and a compatible, built MiniPerf checkout next to this
repository, the following writes a native k6 browser script. The node ID and
path must be registered with the host for the same reviewed plan; the host
retains the question and authorization. This example selects the Wait link
when the host returns `false`.

```js
import {writeFile} from 'node:fs/promises';
import {snapshot} from '../miniperf/dist/journey/runtime.js';
import {k6BrowserRuntimePlugin} from './k6-browser/ai-runtime/plugin.ts';

const origin = 'https://shop.example';
const steps = [
  {kind: 'go', url: origin + '/'},
  {kind: 'if', node: {id: 'stock', path: 'steps[1]'}, hasElse: true,
    then: [{kind: 'click', selector: '#buy'}],
    else: [{kind: 'click', selector: '#wait'}]},
];
const source = k6BrowserRuntimePlugin(steps, origin, snapshot.toString(),
  {user: 1, iteration: 1}, 'host');
await writeFile('stock.js', source);
```

Run the generated file only through a launcher that installs the independent
browser verifier, authorizes the reviewed plan, supplies the private descriptor
and environment, and invokes `k6 run`. Do not run `k6 archive` with that
descriptor. The code above does not start a provider or prove managed support.

## Verify and package

From the repository root, run the offline generator checks and create the source
archive:

```sh
k6-browser/ai-runtime/test.sh
k6-browser/ai-runtime/build.sh out
```

To run the native browser regression, first build a matching MiniPerf checkout,
install its native browser prerequisites, and make k6 and Chrome available.
The optional path also checks the bundled plugin copy:

```sh
k6-browser/ai-runtime/test.sh ../miniperf
```

The native fixture uses scripted loopback decisions; it does not call a model.
A green local test does not qualify public release, hosted execution, arbitrary
page content or sensitive-value sharing.
