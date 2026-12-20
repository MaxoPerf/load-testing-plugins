import groovy.json.JsonSlurper

// Compile the generated worker without starting its sampler or calling the bridge.
def worker = new GroovyShell().parse(System.in.newReader('UTF-8'))
class JsonSample {
    String getResponseHeaders() { 'Content-Type: application/json' }
    String getRequestHeaders() { '' }
}
def input = '{"echo":"copy of amber-41","items":[{"echo":31415,"password":31415,"state":"ready"}],"credential":{"value":"amber-41"}}'
def masked = worker.protect(new JsonSample(), 'worker-grant', input)
assert !masked.contains('amber-41')
assert !masked.contains('31415')
assert new JsonSlurper().parseText(masked) == [
    echo: '[REDACTED]', items: [[echo: '[REDACTED]', state: 'ready']]
]
