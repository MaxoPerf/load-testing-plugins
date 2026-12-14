/** Standalone JSR223 Assertion. Parameters map variables to JSON paths or response headers. */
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
    if (!(name ==~ /x-(?:[a-z][a-z0-9]{0,30}-){1,3}id/)) throw new IOException()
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
        if (!(result ==~ /[\x21-\x2b\x2d-\x7e]{1,4096}/)) throw new IOException()
    }
    if (result == null) throw new IOException()
    return result
}

boolean readingHeader = false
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
    if (SampleResult.getAssertionResults().any { it.isFailure() || it.isError() }) {
        SampleResult.setStartNextThreadLoop(true)
        return
    }

    def paths = json.readTree(Parameters)
    if (!paths.isObject() || paths.size() == 0) throw new IOException()
    def root = null
    def encoded = [:]
    for (def entry : paths.fields()) {
        def path = entry.value
        if (!(entry.key ==~ /[A-Za-z_]\w{0,63}/)) throw new IOException()
        String key = 'mp_query_value_' + entry.key
        if (!names.add(key)) throw new IOException()
        if (path.isObject()) {
            readingHeader = true
            def header = path.get('header')
            if (path.size() != 1 || !header?.isTextual()) throw new IOException()
            String field = headerValue(SampleResult.getResponseHeaders(), header.textValue())
            encoded[key] = encodeQuery(field)
            readingHeader = false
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
    AssertionResult.setFailureMessage(readingHeader ? 'MiniPerf header correlation failed' : 'MiniPerf JSON correlation failed')
    SampleResult.setStartNextThreadLoop(true)
}
`;
}
