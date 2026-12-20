/** Standalone JSR223 Assertion (Groovy). Pass one step ID in Parameters.
 * The launcher supplies bridge credentials only in the worker environment. */
export function jmeterRuntimePlugin(stepIds:readonly string[],timeoutMs:number,
    /** act, type and read steps. Every other step is an assertion. */
    actions:Record<string,{action:'act'|'type'|'read';save?:string}>={}, controls=false, authorize=false):string {
  if(!Array.isArray(stepIds)||(!stepIds.length&&!controls&&!authorize)||new Set(stepIds).size!==stepIds.length||
     Array.from(stepIds).some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct JMeter runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid JMeter runtime timeout');
  return String.raw`import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import groovy.transform.CompileStatic
import groovy.transform.Field
import java.net.http.*
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.*

// The future completes only after EOF. Bound the body as it arrives, including
// chunked replies without a Content-Length, and cancel on deadline.
@CompileStatic
class RuntimeVerdict implements HttpResponse.BodySubscriber<byte[]> {
    final CompletableFuture<byte[]> result = new CompletableFuture<byte[]>()
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream()
    final int limit
    Flow.Subscription subscription
    RuntimeVerdict(int limit) { this.limit = limit }
    CompletionStage<byte[]> getBody() { result }
    void onSubscribe(Flow.Subscription sub) {
        subscription = sub
        sub.request(Long.MAX_VALUE)
    }
    void onNext(List<ByteBuffer> buffers) {
        for (ByteBuffer buffer : buffers) {
            int length = buffer.remaining()
            if (length > limit - bytes.size()) {
                subscription.cancel()
                result.completeExceptionally(new IOException())
                return
            }
            byte[] data = new byte[length]
            buffer.get(data)
            bytes.write(data, 0, length)
        }
    }
    void onComplete() { result.complete(bytes.toByteArray()) }
    void onError(Throwable error) { result.completeExceptionally(error) }
}

@Field static final Set steps = ${JSON.stringify(stepIds)} as Set
@Field static final SecureRandom attempts = new SecureRandom()
@Field static final ObjectMapper json = new ObjectMapper()
@Field static final ObjectMapper strict = new ObjectMapper()
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
@Field static final Map actions = (Map) new ObjectMapper().readValue(${JSON.stringify(JSON.stringify(actions))}, Map)

static String origin(URL url) {
    int port = url.getPort() < 0 ? url.getDefaultPort() : url.getPort()
    return (url.getProtocol() + '://' + url.getHost()).toLowerCase(Locale.ROOT) + ':' + port
}
@Field static final HttpClient bridge = HttpClient.newBuilder()
    .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
    .followRedirects(HttpClient.Redirect.NEVER).build()

@Field static final privateName = ~/(?i)password|passwd|passcode|secret|token|authorization|cookie|credential|(?:api|private|access)[-_ ]?key|session|signature|email|phone|(?:^|[-_ ])(?:auth|pwd|key|csrf|xsrf|jwt)(?:$|[-_ ])/
@Field static final privateText = ~/(?i)\b(?:Bearer|Basic)\s+\S+|https?:\/\/[^\s"']+|\beyJ[\w-]*\.[\w-]*\.[\w-]*|\b[\w.%+-]+@[\w.-]+\.[a-z]{2,}\b|\b\w*(?:password|passwd|secret|token|authorization|cookie|api[_-]?key|signature)\w*\s*[:=]\s*[^\r\n]*/

static void requirePrivateTransport() {
    if (System.getProperty('jdk.httpclient.HttpClient.log', '') || Boolean.getBoolean('jdk.internal.httpclient.debug') ||
            System.getProperty('javax.net.debug') != null) throw new IOException()
}

static HttpRequest.Builder bridgeRequest(String port, String path, String token, boolean redacted) {
    def builder = HttpRequest.newBuilder(URI.create('http://127.0.0.1:' + port + path))
        .header('Content-Type', 'application/json').header('Authorization', 'Bearer ' + token)
    if (redacted) builder.header('X-MiniPerf-Redacted', '1')
    return builder
}

Map protect(sample, String token, String body) {
    def secrets = [token] as Set
    // Only the first pair of a Set-Cookie field is a value. The rest are attributes such as Path=/.
    def addCookie = { String field, boolean attributes = false ->
        for (String item : field.split(';')) {
            int eq = item.indexOf('=')
            if (eq > 0) secrets.add(item.substring(eq + 1).trim().replaceAll(/^"|"$/, ''))
            if (attributes) break
        }
    }
    // A HEAD reply describes the resource a GET would return. Its type is not evidence.
    boolean head = body.isEmpty() && sample.metaClass.respondsTo(sample, 'getHTTPMethod') && sample.getHTTPMethod() == 'HEAD'
    def cookies = sample.metaClass.respondsTo(sample, 'getCookies') ? sample.getCookies() : null
    if (cookies) {
        if (cookies.length() > 65536) throw new IOException()
        addCookie(cookies)
    }
    String type = null
    for (boolean response : [false, true]) {
        String headers = response ? sample.getResponseHeaders() : sample.getRequestHeaders()
        if (!headers) continue
        if (headers.length() > 65536) throw new IOException()
        for (String line : headers.readLines()) {
            int separator = line.indexOf(':')
            if (separator <= 0) continue
            String name = line.substring(0, separator).trim()
            if (response && !head && name.equalsIgnoreCase('Content-Type')) {
                if (type != null) throw new IOException()
                type = line.substring(separator + 1).split(';', 2)[0].trim().toLowerCase(Locale.ROOT)
                if (!(type ==~ /text\/plain|application\/(?:[a-z0-9._-]+\+)?json/)) throw new IOException()
            }
            if (!privateName.matcher(name).find()) continue
            String field = line.substring(separator + 1).trim()
            secrets.add(field)
            secrets.add(field.replaceFirst(/(?i)^(?:bearer|basic)\s+/, ''))
            if (name =~ /(?i)cookie/) addCookie(field, name ==~ /(?i)set-cookie/)
        }
    }
    if (secrets.size() > 128) throw new IOException()
    def inspect = { String value ->
        for (String secret : secrets) {
            if (secret && value.contains(secret)) throw new IOException()
        }
    }
    inspect(body)
    if (head) return [body:body, redacted:false]
    if (!(type?.endsWith('json') || (body =~ /^\s*[\[{"]/))) {
        if (body.stripLeading().startsWith('<')) throw new IOException()
        String masked = privateText.matcher(body).replaceAll('[REDACTED]')
        if (masked.getBytes(StandardCharsets.UTF_8).length > 32768) throw new IOException()
        return [body:masked, redacted:masked != body]
    }
    def root = strict.readTree(body)
    if (root == null || root.isMissingNode()) throw new IOException()
    def privateValues = [] as Set
    def collect
    collect = { node, boolean hidden, int depth ->
        if (depth > 16 || privateValues.size() > 128) throw new IOException()
        if (node.isObject()) node.fields().each { entry ->
            inspect(entry.key)
            collect(entry.value, hidden || privateName.matcher(entry.key).find(), depth + 1)
        } else if (node.isArray()) node.each { collect(it, hidden, depth + 1) }
        else if (node.isTextual() || node.isNumber()) {
            String value = node.asText()
            inspect(value)
            if (hidden && value) privateValues.add(value)
        }
    }
    collect(root, false, 0)
    if (privateValues.size() > 128) throw new IOException()
    boolean altered = false
    def redacted = json.getNodeFactory().textNode('[REDACTED]')
    def repeated = { String text -> privateValues.any { secret -> text.contains(secret) } }
    def mask
    mask = { node ->
        if (node.isObject()) {
            for (String name : node.fieldNames().toList()) {
                if (repeated(name) || privateText.matcher(name).find()) throw new IOException()
                if (privateName.matcher(name).find()) {
                    // The bridge also collects private values. Keep the public mask out of that set.
                    node.remove(name)
                    altered = true
                } else node.set(name, mask(node.get(name)))
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) node.set(i, mask(node.get(i)))
        } else if ((node.isTextual() || node.isNumber()) &&
                   (repeated(node.asText()) || privateText.matcher(node.asText()).find())) {
            altered = true
            return redacted
        }
        return node
    }
    def result = mask(root)
    if (!altered) return [body:body, redacted:false]
    String masked = json.writeValueAsString(result)
    if (masked.getBytes(StandardCharsets.UTF_8).length > 32768) throw new IOException()
    return [body:masked, redacted:true]
}

${controls ? controlScript(timeoutMs, authorize) : authorize ? authorizationScript(timeoutMs) : ''}// Do not spend a grant on a sample whose status or earlier live check failed.
if (SampleResult.isStopThread()) return
if (SampleResult.getAssertionResults().any { it.isFailure() || it.isError() }) {
    if (!SampleResult.isStopThread()) SampleResult.setStartNextThreadLoop(true)
    return
}

String failure = 'Invalid MiniPerf runtime configuration'
boolean negative = false
try {
    requirePrivateTransport()
    String protocol = System.getenv('MINIPERF_RUNTIME_PROTOCOL')
    ${controls ? "if (protocol == '3') protocol = '2'\n    " : ''}if (protocol != null && protocol != '1' && protocol != '2') return
    String port = System.getenv('MINIPERF_RUNTIME_PORT')
    String token = System.getenv('MINIPERF_RUNTIME_TOKEN')
    String scenario = ctx.threadGroup.name
    int vu = ctx.threadNum + 1
    int iteration = vars.iteration - 1
    if (!steps.contains(Parameters) || !(port ==~ /[1-9][0-9]{0,4}/) || port.toInteger() > 65535 ||
        !(token ==~ /[A-Za-z0-9_-]{32,128}/) || !scenario || scenario.length() > 128 ||
        (scenario =~ /[\x00-\x1f\x7f]/) || vu < 1 || iteration < 0) return

    failure = 'Invalid or oversized MiniPerf runtime response evidence'
    String code = SampleResult.getResponseCode()
    byte[] data = SampleResult.getResponseData()
    if (!(code ==~ /[1-5][0-9]{2}/) || data == null || data.length > 32768) return
    String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
    failure = 'Unsafe MiniPerf runtime evidence'
    def evidence = protect(SampleResult, token, body)
    byte[] payload = json.writeValueAsBytes([stepId:Parameters, vu:vu, iteration:iteration,
        scenario:scenario, status:code.toInteger(), body:evidence.body])
    if (payload.length > 131072) return

    // Direct loopback, outside JMeter samplers, cookies and KPI accounting.
    failure = 'MiniPerf runtime bridge unavailable'
    String path = protocol == '2' ? '/v2/evaluate' : '/evaluate'
    def builder = bridgeRequest(port, path, token, evidence.redacted)
    String attempt = null
    if (protocol == '2') {
        byte[] nonce = new byte[16]
        attempts.nextBytes(nonce)
        attempt = nonce.encodeHex().toString()
        builder.header('X-MiniPerf-Attempt', attempt)
    }
    def request = builder.timeout(Duration.ofMillis(${timeoutMs})).POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build()
    def step = actions.get(Parameters)
    def pending = bridge.sendAsync(request, { info -> new RuntimeVerdict(step ? 16384 : 256) } as HttpResponse.BodyHandler)
    def reply
    try {
        reply = pending.get(${timeoutMs}, TimeUnit.MILLISECONDS)
    } finally {
        pending.cancel(true)
    }
    if (reply.statusCode() == 504) throw new TimeoutException()
    if (reply.statusCode() != 200) return
    failure = 'Invalid MiniPerf runtime verdict'
    if (attempt != null) {
        def echoed = reply.headers().allValues('X-MiniPerf-Attempt')
        if (echoed.size() != 1 || echoed.get(0) != attempt) return
    }
    String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString()
    // The host is stopping the run. Keep this sample and end this thread.
    if (text == '{"outcome":"stop"}') {
        SampleResult.setStopThread(true)
        failure = null
        return
    }
    if (step) {
        // act, type and read accept only their own kind of answer.
        def answer = strict.readTree(text)
        boolean read = step.action == 'read'
        List keys = read ? ['outcome', 'value'] : ['outcome', 'method', 'url']
        if (answer == null || !answer.isObject() || answer.fieldNames().toList() != keys ||
                !keys.every { answer.get(it).isTextual() } ||
                answer.get('outcome').textValue() != (read ? 'value' : 'request')) return
        if (read) {
            String value = answer.get('value').textValue()
            if (!value || !StandardCharsets.UTF_8.newEncoder().canEncode(value) ||
                    value.getBytes(StandardCharsets.UTF_8).length > 4096) return
            // The same encoding as an extracted value, so a later query can use it.
            vars.put('mp_query_value_' + step.save,
                URLEncoder.encode(value, 'UTF-8').replace('+', '%20').replace('*', '%2A').replace('%7E', '~'))
        } else {
            String target = answer.get('url').textValue()
            vars.put('mp_next_method', answer.get('method').textValue())
            vars.put('mp_next_url', target)
            vars.put('mp_next_same', String.valueOf(origin(SampleResult.getURL()) == origin(new URL(target))))
        }
        failure = null
        return
    }
    def decision = text =~ /[ \t\r\n]*\{[ \t\r\n]*"outcome"[ \t\r\n]*:[ \t\r\n]*"(pass|fail)"[ \t\r\n]*\}[ \t\r\n]*/
    if (!decision.matches()) return
    negative = decision.group(1) == 'fail'
    failure = negative ? 'MiniPerf runtime assertion failed' : null
} catch (InterruptedException ignored) {
    Thread.currentThread().interrupt()
} catch (Exception error) {
    if (error instanceof TimeoutException || error.cause instanceof HttpTimeoutException)
        failure = 'MiniPerf runtime bridge timed out'
} finally {
    if (failure != null) {
        AssertionResult.setFailure(true)
        AssertionResult.setFailureMessage(failure)
        if (negative) SampleResult.setStartNextThreadLoop(true)
        else SampleResult.setStopThread(true)
    }
}
`;
}

// An ignored sampler runs just before the measured request. Only an authenticated
// reply can set the one-use, thread-local permission consumed by its IfController.
function authorizationScript(timeoutMs:number) {
  return String.raw`if (!binding.hasVariable('AssertionResult')) {
    SampleResult.setIgnore()
    vars.remove('mp_authorized')
    try {
        requirePrivateTransport()
        String port = System.getenv('MINIPERF_RUNTIME_PORT')
        String token = System.getenv('MINIPERF_RUNTIME_TOKEN')
        if (System.getenv('MINIPERF_RUNTIME_PROTOCOL') != '2' ||
                !(port ==~ /[1-9][0-9]{0,4}/) || port.toInteger() > 65535 ||
                !(token ==~ /[A-Za-z0-9_-]{32,128}/)) throw new IOException()
        def command = json.readValue(Parameters, Map)
        if (command.op != 'authorize') throw new IOException()
        def frame = command.request + [scenario:ctx.threadGroup.name, vu:ctx.threadNum + 1, iteration:vars.iteration - 1]
        byte[] nonce = new byte[16]
        attempts.nextBytes(nonce)
        String attempt = nonce.encodeHex().toString()
        def request = bridgeRequest(port, '/v2/authorize', token, false)
            .header('X-MiniPerf-Attempt', attempt).timeout(Duration.ofMillis(${timeoutMs}))
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(frame))).build()
        def pending = bridge.sendAsync(request, { info -> new RuntimeVerdict(256) } as HttpResponse.BodyHandler)
        def reply
        try {
            reply = pending.get(${timeoutMs}, TimeUnit.MILLISECONDS)
        } finally {
            pending.cancel(true)
        }
        if (reply.statusCode() != 200 || reply.headers().allValues('X-MiniPerf-Attempt') != [attempt])
            throw new IOException()
        def result = strict.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString())
        if (!result?.isObject() || result.size() != 1 || result.get('outcome')?.textValue() != 'authorized')
            throw new IOException()
        vars.put('mp_authorized', frame.stepId)
    } catch (Exception error) {
        if (error instanceof InterruptedException) Thread.currentThread().interrupt()
        log.error('MiniPerf request authorization failed. Check the bridge and grant.')
        SampleResult.setSuccessful(false)
        SampleResult.setStopThread(true)
    }
    return
}

`;
}

// JSR223 samplers use the same Groovy file as any legacy assertions in the plan.
// Ignored samplers leave prev pointing at the last measured HTTP response.
function controlScript(timeoutMs:number, authorize:boolean) {
  return String.raw`if (!binding.hasVariable('AssertionResult') || Parameters == '{"op":"verify"}') {
    // The final assertion can close an active visit on a failed application sample.
    if (!binding.hasVariable('AssertionResult')) SampleResult.setIgnore()
    boolean setup = true
    def state = vars.getObject('mp_state')
    if (state?.iteration != vars.iteration) {
        state = [iteration:vars.iteration, saved:[:], visits:[]]
        vars.putObject('mp_state', state)
    }
    List visits = state.visits
    def now = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
    def remaining = {
        long left = visits ? visits.last().deadline - now() : Long.MAX_VALUE
        if (left <= 0 || Thread.currentThread().isInterrupted()) throw new TimeoutException()
        return left
    }
    def send
    try {
        requirePrivateTransport()
        def command = json.readValue(Parameters, Map)
        setup = command.op == 'handshake'
        String port = System.getenv('MINIPERF_RUNTIME_PORT')
        String token = System.getenv('MINIPERF_RUNTIME_TOKEN')
        if (System.getenv('MINIPERF_RUNTIME_PROTOCOL') != '3' ||
                !(port ==~ /[1-9][0-9]{0,4}/) || port.toInteger() > 65535 ||
                !(token ==~ /[A-Za-z0-9_-]{32,128}/)) throw new IOException()
        ${authorize ? `if (command.op == 'authorize') {
            vars.remove('mp_authorized')
            long timeout = Math.min(${timeoutMs}L, remaining())
            def frame = command.request + [scenario:ctx.threadGroup.name, vu:ctx.threadNum + 1, iteration:vars.iteration - 1]
            byte[] nonce = new byte[16]
            attempts.nextBytes(nonce)
            String attempt = nonce.encodeHex().toString()
            def request = bridgeRequest(port, '/v2/authorize', token, false)
                .header('X-MiniPerf-Attempt', attempt).timeout(Duration.ofMillis(timeout))
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(frame))).build()
            def pending = bridge.sendAsync(request, { info -> new RuntimeVerdict(256) } as HttpResponse.BodyHandler)
            def reply
            try {
                reply = pending.get(timeout, TimeUnit.MILLISECONDS)
            } finally {
                pending.cancel(true)
            }
            remaining()
            if (reply.statusCode() != 200 || reply.headers().allValues('X-MiniPerf-Attempt') != [attempt]) throw new IOException()
            def result = strict.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString())
            if (!result?.isObject() || result.size() != 1 || result.get('outcome')?.textValue() != 'authorized') throw new IOException()
            vars.put('mp_authorized', frame.stepId)
            return
        }` : ''}
        send = { Map frame, boolean redacted = false ->
            boolean failing = frame.outcome == 'operational_failure'
            long timeout = failing ? 1000L : Math.min(${timeoutMs}L, remaining())
            byte[] data = json.writeValueAsBytes([schemaVersion:3] + frame)
            if (data.length > 131072) throw new IOException()
            def request = bridgeRequest(port, '/v3/control', token, redacted)
                .timeout(Duration.ofMillis(timeout)).POST(HttpRequest.BodyPublishers.ofByteArray(data)).build()
            def pending = bridge.sendAsync(request, { info -> new RuntimeVerdict(256) } as HttpResponse.BodyHandler)
            def reply
            try {
                reply = pending.get(timeout, TimeUnit.MILLISECONDS)
            } finally {
                pending.cancel(true)
            }
            if (!failing) remaining()
            if (reply.statusCode() != 200) throw new IOException()
            def text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body())).toString()
            def result = strict.readTree(text)
            if (!result?.isObject() || !result.get('schemaVersion')?.isInt() ||
                    result.get('schemaVersion').intValue() != 3) throw new IOException()
            if (frame.kind == 'observation') {
                if (result.size() != 4 || result.get('kind')?.textValue() != 'decision' ||
                        result.get('observationId')?.textValue() != frame.observationId) throw new IOException()
                def value = result.get('value')
                def labels = visits.last().node.labels
                if (labels != null) {
                    if (!value?.isTextual() || !labels.contains(value.textValue())) throw new IOException()
                    return value.textValue()
                }
                if (!value?.isBoolean()) throw new IOException()
                return value.booleanValue()
            }
            if (result.size() != 2 || result.get('kind')?.textValue() != 'acknowledgement') throw new IOException()
        }
        if (setup) {
            send(kind:'handshake', capability:'aiControlV1')
            return
        }
        String key = 'mp_control_' + command.index
        remaining()
        if (command.op == 'verify') {
            if (!SampleResult.isSuccessful() || SampleResult.getAssertionResults().any { it.isFailure() || it.isError() })
                throw new IOException()
            return
        }
        if (command.op == 'pause') {
            Thread.sleep(Math.min(command.ms as long, remaining()))
            remaining()
            return
        }
        if (command.op == 'ifValue') {
            def value = state.saved[command.variable]
            if (command.containsKey('equals')) {
                if (!(value instanceof String) || !(command.equals instanceof String)) throw new IOException()
                value = value == command.equals
            }
            if (!(value instanceof Boolean)) throw new IOException()
            vars.put(key, value ? 'then' : 'else')
            return
        }
        if (command.op == 'guard') {
            vars.put('mp_timeout', Math.min(30000L, remaining()).toString())
            return
        }
        if (command.op == 'start') {
            if (command.destination) state.saved.remove(command.destination)
            def loop = visits.findAll { it.node.kind in ['while', 'until'] }.collect { it.bodyCount }
            long deadline = visits ? visits.last().deadline : Long.MAX_VALUE
            if (command.timeoutMs) deadline = Math.min(deadline, (now() + command.timeoutMs) as long)
            def visit = [node:command, deadline:deadline, attempt:0, bodyCount:0, skippedSlots:(command.slots ?: []).toList(),
                ids:[visitId:UUID.randomUUID().toString(), observationId:null]]
            visits.add(visit)
            send(kind:'visit-start', visitId:visit.ids.visitId, nodeId:command.id, path:command.path,
                user:command.offset + ctx.threadNum * command.stride + 1, iteration:vars.iteration, loop:loop)
            if (command.maxAttempts) {
                vars.put(key, 'again')
                return
            }
            visit.attempt = 1
        }
        def visit = visits.last()
        def node = visit.node
        if (node.index != command.index) throw new IOException()
        if (command.op == 'attempt') {
            if (visit.attempt >= node.maxAttempts) {
                // A new attempt starts only after the previous check and body finished.
                visit.exhausted = visit.attempt == node.maxAttempts && vars.get(key) == 'again'
                throw new IOException()
            }
            if (visit.attempt > 0) Thread.sleep(Math.min(node.intervalMs as long, remaining()))
            remaining()
            visit.attempt++
            if (node.kind == 'until') { visit.bodyCount++; visit.skippedSlots = [] }
        } else if (command.op == 'start' || command.op == 'check') {
            if (!prev?.isSuccessful() || !(prev.responseCode ==~ /[1-5][0-9]{2}/) ||
                    prev.responseData == null || prev.responseData.length > 32768) throw new IOException()
            String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(prev.responseData)).toString()
            def evidence = protect(prev, token, body)
            visit.ids.observationId = UUID.randomUUID().toString()
            def answer = send(visit.ids + [kind:'observation', attempt:visit.attempt,
                evidence:[status:prev.responseCode.toInteger(), body:evidence.body]], evidence.redacted)
            send(visit.ids + [kind:'acknowledgement'])
            if (node.kind == 'decide') {
                state.saved[node.destination] = answer
            } else if (node.kind in ['if','switch']) {
                String slot = node.kind == 'switch' ? 'cases.' + answer : answer ? 'then' : 'else'
                vars.put(key, slot)
                visit.skippedSlots = node.slots - slot
            } else {
                if (node.kind == 'while') {
                    if (answer) { visit.bodyCount++; visit.skippedSlots = [] }
                    else if (!visit.bodyCount) visit.skippedSlots = node.slots
                }
                boolean again = node.kind == 'while' ? answer : !answer
                vars.put(key, again ? 'again' : 'done')
            }
        } else if (command.op == 'terminal') {
            if (node.maxAttempts && vars.get(key) != 'done') throw new IOException()
            visit.closing = true
            send(visit.ids + [kind:'terminal', outcome:'passed', bodyCount:visit.bodyCount, skippedSlots:visit.skippedSlots])
            visits.remove(visits.size() - 1)
        } else throw new IOException()
    } catch (Exception error) {
        if (error instanceof InterruptedException) Thread.currentThread().interrupt()
        // Never repeat a terminal whose acknowledgement was lost.
        if (send && visits && !visits.last().closing) {
            def failed = visits.last()
            try {
                def terminal = failed.ids + [kind:'terminal', outcome:'operational_failure',
                    bodyCount:failed.bodyCount, skippedSlots:failed.skippedSlots]
                if (failed.exhausted) terminal.exhausted = true
                send(terminal)
            } catch (Exception refused) {
                log.error('MiniPerf control receipt was not confirmed')
            }
        }
        log.error('MiniPerf control failed. Check the bridge, evidence and grant.')
        SampleResult.setSuccessful(false)
        if (setup) SampleResult.setStopTestNow(true)
        else SampleResult.setStopThread(true)
    }
    return
}

`;
}
