/** A standalone Python module for Locust HttpUser tasks. */
export function locustCorrelationPlugin():string {
  return String.raw`import json
import re
import time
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


_XML_NAME = r"[A-Za-z_][A-Za-z0-9_-]{0,63}"
_XML_NAME_RE = re.compile(_XML_NAME)
_XML_PATH = re.compile(r"(?:/" + _XML_NAME + r"){1,8}(?:/@" + _XML_NAME + r")?")
_ENTITIES = {"amp": "&", "lt": "<", "gt": ">", "quot": '"', "apos": "'"}
_XML_TOKEN = re.compile(
    r"<!--.*?-->|<(/?)([^\s/>]+)((?:\s+[^\s=/>]+\s*=\s*(?:\"[^\"]*\"|'[^']*'))*)\s*(/?)>|[^<>]+",
    re.DOTALL)
_ATTR = re.compile(r"([^\s=]+)\s*=\s*(?:\"([^\"]*)\"|'([^']*)')")


def _entities(raw):
    if re.search(r"&(?![a-z]+;)", raw):
        raise ValueError()

    def one(match):
        if match.group(1) not in _ENTITIES:
            raise ValueError()
        return _ENTITIES[match.group(1)]

    return re.sub(r"&([a-z]+);", one, raw)


def _public(value):
    if not re.fullmatch(r"[\x20-\x7e]{1,4096}", value):
        raise ValueError()
    return value


def _media(response, allowed):
    if _single_header(response, "content-type").partition(";")[0].strip(" \t").lower() not in allowed:
        raise ValueError()
    raw = response.content
    if not isinstance(raw, bytes) or not 1 <= len(raw) <= 32768:
        raise ValueError()
    return raw.decode("ascii")


def _cookie(response, name):
    if not _KEY.fullmatch(name):
        raise ValueError()
    raw = getattr(getattr(response, "raw", None), "headers", None)
    if not hasattr(raw, "getlist"):
        raise ValueError()
    values = []
    for line in raw.getlist("set-cookie"):
        pair = line.partition(";")[0]
        key, sep, value = pair.partition("=")
        if sep and key.strip() == name:
            values.append(value.strip())
    if len(values) != 1 or not re.fullmatch(r"[\x21-\x7e]{1,4096}", values[0]) \
            or re.search(r"[;,]", values[0]):
        raise ValueError()
    return values[0]


def _parse_xml(text):
    root = {"kids": [], "text": ""}
    stack = [root]
    text = re.sub(r"^<\?xml\s[^>]*\?>", "", text)
    at = 0
    while at < len(text):
        match = _XML_TOKEN.match(text, at)
        if not match:
            raise ValueError()
        at = match.end()
        piece = match.group(0)
        top = stack[-1]
        if piece.startswith("<!--"):
            continue
        if piece[0] != "<":
            if piece.strip():
                if top is root:
                    raise ValueError()
                top["text"] += _entities(piece)
            continue
        if not _XML_NAME_RE.fullmatch(match.group(2)):
            raise ValueError()
        if match.group(1):
            if match.group(2) != top.get("name") or match.group(3) or match.group(4):
                raise ValueError()
            stack.pop()
            continue
        node = {"name": match.group(2), "attrs": {}, "kids": [], "text": ""}
        for attr in _ATTR.finditer(match.group(3)):
            value = attr.group(2) if attr.group(2) is not None else attr.group(3)
            if not _XML_NAME_RE.fullmatch(attr.group(1)) or attr.group(1) in node["attrs"]:
                raise ValueError()
            node["attrs"][attr.group(1)] = _entities(value)
        top["kids"].append(node)
        if not match.group(4):
            stack.append(node)
    if len(stack) != 1 or len(root["kids"]) != 1:
        raise ValueError()
    return root


def _xml(response, path, cache):
    if not _XML_PATH.fullmatch(path):
        raise ValueError()
    if "xml" not in cache:
        cache["xml"] = _parse_xml(_media(response, ("application/xml", "text/xml")))
    steps = path[1:].split("/")
    attribute = steps.pop()[1:] if steps[-1].startswith("@") else None
    node = cache["xml"]
    for step in steps:
        found = [kid for kid in node["kids"] if kid["name"] == step]
        if len(found) != 1:
            raise ValueError()
        node = found[0]
    if attribute is not None:
        if attribute not in node["attrs"]:
            raise ValueError()
        return _public(node["attrs"][attribute])
    if node["kids"]:
        raise ValueError()
    return _public(node["text"])


def _strip_comments(body):
    # Linear scans only: a hostile body must never trigger regex backtracking.
    out = []
    at = 0
    while True:
        start = body.find("<!--", at)
        if start < 0:
            return "".join(out) + body[at:]
        stop = body.find("-->", start + 4)
        if stop < 0:
            raise ValueError()
        out.append(body[at:start])
        at = stop + 3


_NAME_CHAR = re.compile(r"[A-Za-z0-9_:.-]")
_PAIR = re.compile(r"\s*([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:\"([^\"]*)\"|'([^']*)')")
_WORD = re.compile(r"\s*\S*")


def _input_tags(html):
    lower = html.lower()
    tags = []
    at = 0
    while True:
        at = lower.find("<input", at)
        if at < 0:
            return tags
        i = at + 6
        if i < len(html) and _NAME_CHAR.match(html[i]):
            at = i
            continue
        end = -1
        while i < len(html):
            char = html[i]
            if char == ">":
                end = i
                break
            if char in "\"'":
                i = html.find(char, i + 1)
                if i < 0:
                    raise ValueError()
            i += 1
        if end < 0 or end - at > 4096:
            raise ValueError()
        tags.append(html[at + 6:end])
        at = end


def _input_attributes(text):
    attrs = {}
    at = 0
    while at < len(text):
        match = _PAIR.match(text, at)
        if match:
            key = match.group(1).lower()
            if key in attrs:
                raise ValueError()
            attrs[key] = match.group(2) if match.group(2) is not None else match.group(3)
            at = match.end()
        else:
            at += max(1, _WORD.match(text, at).end() - at)
    return attrs


def _html(response, name, cache):
    if not _KEY.fullmatch(name):
        raise ValueError()
    if "html" not in cache:
        cache["html"] = _input_tags(_strip_comments(_media(response, ("text/html",))))
    matches = [attrs for attrs in map(_input_attributes, cache["html"]) if attrs.get("name") == name]
    if len(matches) != 1 or "value" not in matches[0]:
        raise ValueError()
    return _public(_entities(matches[0]["value"]))


def is_value(variables, name, expected):
    """True when the bound value equals the literal and has not expired. An unbound name never matches."""
    until = variables.get(_UNTIL, {}).get(name)
    return name in variables and (until is None or until >= time.monotonic()) and variables[name] == expected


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
    if kind == "setCookie":
        return _cookie(response, name)
    if kind == "xml":
        return _xml(response, name, cache)
    if kind == "html":
        return _html(response, name, cache)
    if kind != "header" or not re.fullmatch(r"x-(?:[a-z][a-z0-9]{0,30}-){1,3}id", name):
        raise ValueError()
    return _single_header(response, name)


_UNTIL = "-until"  # not a valid variable name, so it never collides with one


def extract(response, specs, variables, ttl=None):
    """Call inside catch_response=True. Commit all values together or end the task.

    ttl maps a spec name to milliseconds. An expired value is never sent.
    """
    try:
        if not specs:
            raise ValueError()
        if ttl is None:
            ttl = {}
        if not isinstance(ttl, dict) or any(
                name not in specs or type(ms) is not int or not 1 <= ms <= 3600000
                for name, ms in ttl.items()):
            raise ValueError()
        now = time.monotonic()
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
        until = variables.setdefault(_UNTIL, {})
        for name in pending:
            until.pop(name, None)
            if name in ttl:
                until[name] = now + ttl[name] / 1000
    except Exception:
        variables.clear()
        response.failure("MiniPerf extraction failed")
        raise RescheduleTask() from None


def query(mapping, variables):
    """Return raw strings for HttpUser's params argument. Never interpolate a URL."""
    try:
        now = time.monotonic()
        until = variables.get(_UNTIL, {})
        if any(until.get(name, now) < now for name in mapping.values()):
            raise ValueError()
        return {key: _value(variables[name]) for key, name in mapping.items()}
    except Exception:
        raise RuntimeError("MiniPerf query binding failed") from None
`;
}
