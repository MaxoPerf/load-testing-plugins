/** Standalone JSR223 Assertion. Parameters map variables to JSON paths. */
export function jmeterCorrelationPlugin(): string {
  return String.raw`import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import groovy.transform.Field
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

@Field static final ObjectMapper json = new ObjectMapper()
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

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
    byte[] data = SampleResult.getResponseData()
    if (!data || data.length > 32768) throw new IOException()
    def root = json.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString())
    def encoded = [:]
    for (def entry : paths.fields()) {
        def path = entry.value
        if (!(entry.key ==~ /[A-Za-z_]\w{0,63}/) || !path.isArray() || path.size() < 1 || path.size() > 16)
            throw new IOException()
        String key = 'mp_query_value_' + entry.key
        if (!names.add(key)) throw new IOException()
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
        encoded[key] = URLEncoder.encode(value, 'UTF-8').replace('+', '%20').replace('*', '%2A').replace('%7E', '~')
    }
    // Publish atomically after every path has passed validation.
    encoded.each { key, value -> vars.put(key, value) }
} catch (Exception ignored) {
    AssertionResult.setFailure(true)
    AssertionResult.setFailureMessage('MiniPerf JSON correlation failed')
    SampleResult.setStartNextThreadLoop(true)
}
`;
}
