/** Standalone JSR223 Assertion. Parameters map variables to response fields. */
export function jmeterCorrelationPlugin(): string {
  return String.raw`import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import groovy.transform.Field
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

@Field static final ObjectMapper json = new ObjectMapper()
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

static String encodeQuery(String value) {
    return URLEncoder.encode(value, 'UTF-8').replace('+', '%20').replace('*', '%2A').replace('%7E', '~')
}

static String headerValue(String headers, String name) {
    String result = null
    boolean previousMatch = false
    for (String line : (headers ?: '').readLines()) {
        // JMeter renders each response field as "Name: value". Reject
        // continuations and repeated or comma-joined values.
        if (previousMatch && (line.startsWith(' ') || line.startsWith('\t'))) throw new IOException()
        previousMatch = false
        int colon = line.indexOf(':')
        if (colon < 1) continue
        String field = line.substring(0, colon)
        if (!field.equalsIgnoreCase(name) || !(field ==~ /[A-Za-z0-9-]+/)) continue
        if (result != null) throw new IOException()
        previousMatch = true
        result = line.substring(colon + 1)
        if (result.startsWith(' ')) result = result.substring(1)
        if (result.contains(',')) throw new IOException()
        if (name != 'content-type' && !(result ==~ /[\x21-\x7e]{1,4096}/)) throw new IOException()
    }
    if (result == null) throw new IOException()
    return result
}

static String locationValue(String target, String selector, URL source) {
    if (!(selector ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/) || target.startsWith('//') ||
            target.contains('#') || target.contains('\\')) throw new IOException()
    int mark = target.indexOf('?')
    if (mark < 0) throw new IOException()
    String path = target.substring(0, mark)
    if (path =~ /^[A-Za-z][A-Za-z0-9+.\-]*:/) {
        // Compare origins as text. Never resolve a host or navigate the redirect.
        def absolute = path =~ /(?i)^(https?):\/\/([^\/]+)(?:\/.*)?$/
        if (!absolute.matches() || !absolute.group(1).equalsIgnoreCase(source.getProtocol()))
            throw new IOException()
        String authority = absolute.group(2)
        def hostPort = authority =~ /^(\[[0-9a-fA-F:.]+\]|[^:@%\[\]]+)(?::([0-9]+))?$/
        if (!hostPort.matches() || !hostPort.group(1).equalsIgnoreCase(source.getHost()))
            throw new IOException()
        int port = hostPort.group(2) == null ? source.getDefaultPort() : Integer.parseInt(hostPort.group(2))
        if (port != (source.getPort() < 0 ? source.getDefaultPort() : source.getPort()))
            throw new IOException()
    }
    String selected = parsePairs(target.substring(mark + 1).split('&', -1), true).get(selector)
    if (selected == null) throw new IOException()
    return selected
}

// Location queries and form bodies have the same decoding rules. Text
// responses use literal values, including plus signs, spaces and ampersands.
static Map parsePairs(String[] pairs, boolean decode) {
    if (pairs.length > 128) throw new IOException()
    def seen = new HashSet()
    def fields = [:]
    for (String pair : pairs) {
        int sep = pair.indexOf('=')
        if (sep < 1) throw new IOException()
        String key = pair.substring(0, sep)
        if (!(key ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/) || !seen.add(key.toLowerCase(Locale.ROOT)))
            throw new IOException()
        String value = pair.substring(sep + 1)
        if (decode) {
            if (value =~ /%(?![0-9a-fA-F]{2})/) throw new IOException()
            // Malformed UTF-8 produces a replacement character, rejected below.
            value = URLDecoder.decode(value, 'UTF-8')
        }
        if (!(value ==~ /[\x20-\x7e]{1,4096}/)) throw new IOException()
        fields[key] = value
    }
    return fields
}

static Map bodyFields(String headers, byte[] data, boolean form) {
    if (!data || data.length > 32768) throw new IOException()
    String media = headerValue(headers, 'content-type').split(';', 2)[0]
        .replaceAll(/^[ \t]+|[ \t]+\z/, '').toLowerCase(Locale.ROOT)
    String body = StandardCharsets.US_ASCII.newDecoder().decode(ByteBuffer.wrap(data)).toString()
    if (form) {
        if (media != 'application/x-www-form-urlencoded' || !(body ==~ /[\x21-\x7e]+/)) throw new IOException()
        return parsePairs(body.split('&', -1), true)
    }
    if (media != 'text/plain') throw new IOException()
    return parsePairs(body.replaceFirst(/\r?\n\z/, '').split(/\r?\n/, -1), false)
}

String failure = 'MiniPerf JSON correlation failed'
try {
    // JMeter variables survive loop boundaries. Keep only the current thread's
    // names so we can discard all previous outputs before the first extraction.
    def iteration = vars.iteration
    def names = vars.getObject('mp_query_names')
    if (names == null || vars.getObject('mp_query_iteration') != iteration) {
        if (names != null) names.each { vars.remove(it) }
        names = new HashSet()
        vars.putObject('mp_query_names', names)
        vars.putObject('mp_query_iteration', iteration)
    }
    def paths = json.readTree(Parameters)
    if (!paths.isObject() || paths.size() == 0) throw new IOException()
    // A loop controller runs this extractor again inside one iteration. Discard its
    // previous pass first, so a skipped, failed or partial pass never leaves an old value.
    for (def entry : paths.fields()) {
        String previous = 'mp_query_value_' + entry.key
        vars.remove(previous)
        names.remove(previous)
    }
    if (SampleResult.getAssertionResults().any { it.isFailure() || it.isError() }) {
        SampleResult.setStartNextThreadLoop(true)
        return
    }

    def root = null
    def encoded = [:]
    def bodies = [:]
    for (def entry : paths.fields()) {
        failure = 'MiniPerf JSON correlation failed'
        def path = entry.value
        if (!(entry.key ==~ /[A-Za-z_]\w{0,63}/)) throw new IOException()
        String key = 'mp_query_value_' + entry.key
        names.add(key)
        if (path.isObject()) {
            if (path.has('form') || path.has('text')) {
                failure = 'MiniPerf body correlation failed'
                String kind = path.has('form') ? 'form' : 'text'
                def selector = path.get(kind)
                if (path.size() != 1 || !selector.isTextual() ||
                        !(selector.textValue() ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/)) throw new IOException()
                if (!bodies.containsKey(kind))
                    bodies[kind] = bodyFields(SampleResult.getResponseHeaders(), SampleResult.getResponseData(), kind == 'form')
                String value = bodies[kind].get(selector.textValue())
                if (value == null) throw new IOException()
                encoded[key] = encodeQuery(value)
                continue
            }
            failure = 'MiniPerf header correlation failed'
            def header = path.get('header')
            def location = path.get('location')
            if (path.size() != 1) throw new IOException()
            String field
            if (location?.isTextual()) {
                String target = headerValue(SampleResult.getResponseHeaders(), 'location')
                field = locationValue(target, location.textValue(), SampleResult.getURL())
            } else if (header?.isTextual() && header.textValue() ==~ /x-(?:[a-z][a-z0-9]{0,30}-){1,3}id/) {
                field = headerValue(SampleResult.getResponseHeaders(), header.textValue())
            } else {
                throw new IOException()
            }
            encoded[key] = encodeQuery(field)
            continue
        }
        if (!path.isArray() || path.size() < 1 || path.size() > 16) throw new IOException()
        if (root == null) {
            byte[] data = SampleResult.getResponseData()
            if (!data || data.length > 32768) throw new IOException()
            root = json.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString())
        }
        def node = root
        for (def part : path) {
            if (part.isTextual() && node?.isObject() && part.textValue() ==~ /[A-Za-z_]\w{0,63}/) {
                node = node.get(part.textValue())
            } else if (part.isIntegralNumber() && part.canConvertToInt() && node?.isArray()) {
                int index = part.intValue()
                if (index < 0 || index > 65535 || index >= node.size()) throw new IOException()
                node = node.get(index)
            } else {
                throw new IOException()
            }
        }
        if (!node?.isTextual()) throw new IOException()
        String value = node.textValue()
        if (!value || !StandardCharsets.UTF_8.newEncoder().canEncode(value) || value.getBytes(StandardCharsets.UTF_8).length > 4096)
            throw new IOException()
        encoded[key] = encodeQuery(value)
    }
    // Publish atomically after every path has passed validation.
    encoded.each { key, value -> vars.put(key, value) }
} catch (Exception ignored) {
    AssertionResult.setFailure(true)
    AssertionResult.setFailureMessage(failure)
    SampleResult.setStartNextThreadLoop(true)
}
`;
}
