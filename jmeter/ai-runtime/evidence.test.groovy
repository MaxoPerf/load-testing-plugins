import groovy.json.JsonSlurper

// Compile the generated worker without starting its sampler or calling the bridge.
def worker = new GroovyShell().parse(System.in.newReader('UTF-8'))
class JsonSample {
    String type = 'application/json'
    String getResponseHeaders() { 'Content-Type: ' + type }
    String getRequestHeaders() { '' }
}
def input = '{"echo":"copy of amber-41","items":[{"echo":31415,"password":31415,"state":"ready"}],"credential":{"value":"amber-41"}}'
def evidence = worker.protect(new JsonSample(), 'worker-grant', input)
assert evidence.redacted
def masked = evidence.body
assert !masked.contains('amber-41')
assert !masked.contains('31415')
assert new JsonSlurper().parseText(masked) == [
    echo: '[REDACTED]', items: [[echo: '[REDACTED]', state: 'ready']]
]

for (def row : [
    ['application/json', '{"token":"private"}', '{}', true],
    ['application/json', '["Bearer sample"]', '["[REDACTED]"]', true],
    ['application/json', '"Bearer sample"', '"[REDACTED]"', true],
    ['text/plain', 'Visit https://example.test/items', 'Visit [REDACTED]', true],
    ['application/json', ' { "state" : "ready" } ', ' { "state" : "ready" } ', false],
    ['text/plain', 'already [REDACTED]', 'already [REDACTED]', false]
]) {
    def (type, body, expected, redacted) = row
    def result = worker.protect(new JsonSample(type:type), 'worker-grant', body)
    assert result == [body:expected, redacted:redacted]
    for (String path : ['/evaluate', '/v2/evaluate', '/v3/control']) {
        def headers = worker.bridgeRequest('8080', path, 'worker-grant', result.redacted).build().headers()
        assert headers.allValues('X-MiniPerf-Redacted') == (redacted ? ['1'] : [])
    }
}

// A HEAD reply is bodyless and its type belongs to the resource, so it is not unsupported evidence.
class HeadSample extends JsonSample {
    String getResponseHeaders() { 'Content-Type: text/html' }
    String getHTTPMethod() { 'HEAD' }
}
assert worker.protect(new HeadSample(), 'worker-grant', '') == [body:'', redacted:false]

// Set-Cookie attributes such as Path=/ are not credentials. Only the cookie value is.
class CookieSample extends JsonSample {
    String getResponseHeaders() { 'Content-Type: application/json\nSet-Cookie: sid=amber-41; Path=/; HttpOnly' }
}
assert worker.protect(new CookieSample(), 'worker-grant', '{"url":"/orders"}') == [body:'{"url":"/orders"}', redacted:false]
try {
    worker.protect(new CookieSample(), 'worker-grant', '{"note":"amber-41"}')
    assert false: 'cookie value accepted'
} catch (IOException expected) {
}
