/** Standalone JSR223 Assertion (Groovy). Pass one step ID in Parameters.
 * The launcher supplies bridge credentials only in the worker environment. */
export function jmeterRuntimePlugin(stepIds:readonly string[],timeoutMs:number,
    /** act, type and read steps. Every other step is an assertion. */
    actions:Record<string,{action:'act'|'type'|'read';save?:string}>={}):string {
  if(!Array.isArray(stepIds)||!stepIds.length||new Set(stepIds).size!==stepIds.length||
     Array.from(stepIds).some(id=>typeof id!=='string'||!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(id)))
    throw Error('Expected distinct JMeter runtime step IDs');
  if(!Number.isInteger(timeoutMs)||timeoutMs<1||timeoutMs>120000)
    throw Error('Invalid JMeter runtime timeout');
  return String.raw`import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationFeature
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

void protect(sample, String token, String body) {
    def secrets = [token] as Set
    def addCookie = { String field ->
        for (String item : field.split(';')) {
            int eq = item.indexOf('=')
            if (eq > 0) secrets.add(item.substring(eq + 1).trim().replaceAll(/^"|"$/, ''))
        }
    }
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
            if (response && name.equalsIgnoreCase('Content-Type')) {
                if (type != null) throw new IOException()
                type = line.substring(separator + 1).split(';', 2)[0].trim().toLowerCase(Locale.ROOT)
                if (!(type ==~ /text\/plain|application\/(?:[a-z0-9._-]+\+)?json/)) throw new IOException()
            }
            if (!(name =~ /(?i)password|passwd|passcode|secret|token|authorization|cookie|credential|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|session|signature|^pwd$/)) continue
            String field = line.substring(separator + 1).trim()
            secrets.add(field)
            secrets.add(field.replaceFirst(/(?i)^(?:bearer|basic)\s+/, ''))
            if (name =~ /(?i)cookie/) addCookie(field)
        }
    }
    if (secrets.size() > 128) throw new IOException()
    def inspect = { String value ->
        for (String secret : secrets) {
            if (secret && value.contains(secret)) throw new IOException()
        }
    }
    inspect(body)
    // Scan decoded keys and strings too, including duplicate fields.
    if (type?.endsWith('json') || (body =~ /^\s*[\[{"]/)) {
        json.factory.createParser(body).withCloseable { parser ->
            def root = parser.parsingContext
            while (parser.nextToken() != null) {
                if (parser.currentToken() in [JsonToken.FIELD_NAME, JsonToken.VALUE_STRING]) inspect(parser.text)
            }
            if (root.entryCount != 1) throw new IOException()
        }
    }
}

// Do not spend a grant on a sample whose status or earlier live check failed.
if (SampleResult.isStopThread()) return
if (SampleResult.getAssertionResults().any { it.isFailure() || it.isError() }) {
    if (!SampleResult.isStopThread()) SampleResult.setStartNextThreadLoop(true)
    return
}

String failure = 'Invalid MiniPerf runtime configuration'
boolean negative = false
try {
    String protocol = System.getenv('MINIPERF_RUNTIME_PROTOCOL')
    if (protocol != null && protocol != '1' && protocol != '2') return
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
    protect(SampleResult, token, body)
    byte[] payload = json.writeValueAsBytes([stepId:Parameters, vu:vu, iteration:iteration,
        scenario:scenario, status:code.toInteger(), body:body])
    if (payload.length > 131072) return

    // Direct loopback, outside JMeter samplers, cookies and KPI accounting.
    failure = 'MiniPerf runtime bridge unavailable'
    String path = protocol == '2' ? '/v2/evaluate' : '/evaluate'
    def builder = HttpRequest.newBuilder(URI.create('http://127.0.0.1:' + port + path))
        .header('Content-Type', 'application/json').header('Authorization', 'Bearer ' + token)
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
