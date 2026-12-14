/** A standalone Python module for Locust HttpUser tasks. */
export function locustCorrelationPlugin():string {
  return String.raw`import json
import re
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


def _header(response, rule):
    name = rule.get("header")
    if len(rule) != 1 or not re.fullmatch(r"x-(?:[a-z][a-z0-9]{0,30}-){1,3}id", name):
        raise ValueError()
    # Requests joins repeated headers with commas. Check raw lines too when available.
    raw = getattr(getattr(response, "raw", None), "headers", None)
    if hasattr(raw, "getlist"):
        values = raw.getlist(name)
    else:
        values = [v for k, v in response.headers.items() if k.lower() == name]
    if len(values) != 1 or not re.fullmatch(r"[\x21-\x2b\x2d-\x7e]{1,4096}", values[0]):
        raise ValueError()
    return values[0]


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
        pending = {}
        for name, path in specs.items():
            if name in variables:
                raise ValueError()
            if isinstance(path, dict):
                pending[name] = _header(response, path)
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
