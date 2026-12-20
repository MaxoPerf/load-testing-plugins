/** A standalone Python module for Locust HttpUser tasks. */
export function locustCorrelationPlugin():string {
  return String.raw`import json
import re
from urllib.parse import unquote_plus, urlsplit

from locust.exception import RescheduleTask


def _object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError()
    return result


def _invalid_constant(_):
    raise ValueError()


def _value(value):
    if not isinstance(value, str) or not 1 <= len(value.encode("utf-8")) <= 4096:
        raise ValueError()
    return value


def _single_header(response, name):
    # Requests joins repeated headers with commas. Check raw lines too when available.
    raw = getattr(getattr(response, "raw", None), "headers", None)
    if hasattr(raw, "getlist"):
        values = raw.getlist(name)
    else:
        values = [v for k, v in response.headers.items() if k.lower() == name]
    if len(values) != 1 or "," in values[0]:
        raise ValueError()
    if name != "content-type" and not re.fullmatch(r"[\x21-\x7e]{1,4096}", values[0]):
        raise ValueError()
    return values[0]


def _origin(url):
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError()
    if not re.fullmatch(r"(?:\[[a-fA-F0-9:.]+\]|[^\[\]@:]+)(?::[0-9]+)?", parsed.netloc):
        raise ValueError()
    port = parsed.port
    if port is None:
        port = 443 if parsed.scheme == "https" else 80
    return parsed.scheme, parsed.hostname, port


_KEY = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,63}")


def _location(response, name):
    if not _KEY.fullmatch(name):
        raise ValueError()
    location = _single_header(response, "location")
    if location.startswith("//") or "#" in location or "\\" in location:
        raise ValueError()
    path, _, query_text = location.partition("?")
    if ":" in path.split("/", 1)[0] and _origin(path) != _origin(response.url):
        raise ValueError()
    return _fields(query_text.split("&"), encoded=True)[name]


def _fields(pairs, encoded):
    if not 1 <= len(pairs) <= 128:
        raise ValueError()
    seen = set()
    fields = {}
    for pair in pairs:
        key, sep, value = pair.partition("=")
        if not sep or not _KEY.fullmatch(key) or key.lower() in seen:
            raise ValueError()
        seen.add(key.lower())
        if encoded:
            # unquote_plus leaves malformed escapes untouched by default.
            if re.search(r"%(?![0-9a-fA-F]{2})", value):
                raise ValueError()
            value = unquote_plus(value, errors="strict")
        if not re.fullmatch(r"[\x20-\x7e]{1,4096}", value):
            raise ValueError()
        fields[key] = value
    return fields


def _body_fields(response, kind):
    media = _single_header(response, "content-type").partition(";")[0].strip(" \t").lower()
    expected = "application/x-www-form-urlencoded" if kind == "form" else "text/plain"
    raw = response.content
    if media != expected or not isinstance(raw, bytes) or not 1 <= len(raw) <= 32768:
        raise ValueError()
    body = raw.decode("ascii")
    if kind == "form":
        if not re.fullmatch(r"[\x21-\x7e]+", body):
            raise ValueError()
        return _fields(body.split("&"), encoded=True)
    lines = body.replace("\r\n", "\n").removesuffix("\n").split("\n")
    return _fields(lines, encoded=False)


def _selector(response, rule, cache):
    if len(rule) != 1:
        raise ValueError()
    kind, name = next(iter(rule.items()))
    if kind in ("form", "text"):
        if not _KEY.fullmatch(name):
            raise ValueError()
        if kind not in cache:
            cache[kind] = _body_fields(response, kind)
        return cache[kind][name]
    if kind == "location":
        return _location(response, name)
    if kind != "header" or not re.fullmatch(r"x-(?:[a-z][a-z0-9]{0,30}-){1,3}id", name):
        raise ValueError()
    return _single_header(response, name)


def extract(response, specs, variables):
    """Call inside catch_response=True. Commit all values together or end the task."""
    try:
        if not specs:
            raise ValueError()
        if any(isinstance(rule, list) for rule in specs.values()):
            raw = response.content
            if not isinstance(raw, bytes) or len(raw) > 32768:
                raise ValueError()
            body = json.loads(raw.decode("utf-8"), object_pairs_hook=_object,
                              parse_constant=_invalid_constant)
        cache = {}
        pending = {}
        for name, path in specs.items():
            if isinstance(path, dict):
                pending[name] = _selector(response, path, cache)
                continue
            if not isinstance(path, list) or not 1 <= len(path) <= 16:
                raise ValueError()
            value = body
            for key in path:
                if isinstance(value, list):
                    # bool is an int subclass and Python accepts negative indexes.
                    if type(key) is not int or not 0 <= key <= 65535:
                        raise ValueError()
                elif not isinstance(value, dict) or not isinstance(key, str):
                    raise ValueError()
                value = value[key]
            pending[name] = _value(value)
        # A repeated producer, such as a loop body, replaces its previous capture atomically.
        variables.update(pending)
    except Exception:
        variables.clear()
        response.failure("MiniPerf extraction failed")
        raise RescheduleTask() from None


def query(mapping, variables):
    """Return raw strings for HttpUser's params argument. Never interpolate a URL."""
    try:
        return {key: _value(variables[name]) for key, name in mapping.items()}
    except Exception:
        raise RuntimeError("MiniPerf query binding failed") from None
`;
}
