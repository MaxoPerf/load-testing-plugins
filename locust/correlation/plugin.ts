/** A standalone Python module for Locust HttpUser tasks. */
export function locustCorrelationPlugin():string {
  return String.raw`import json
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


def extract(response, specs, variables):
    """Call inside catch_response=True. Commit all values together or end the task."""
    try:
        raw = response.content
        if not isinstance(raw, bytes) or len(raw) > 32768:
            raise ValueError()
        body = json.loads(raw.decode("utf-8"), object_pairs_hook=_object,
                          parse_constant=_invalid_constant)
        pending = {}
        for name, path in specs.items():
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
        response.failure("MiniPerf JSON extraction failed")
        raise RescheduleTask() from None


def query(mapping, variables):
    """Return raw strings for HttpUser's params argument. Never interpolate a URL."""
    try:
        return {key: _value(variables[name]) for key, name in mapping.items()}
    except Exception:
        raise RuntimeError("MiniPerf query binding failed") from None
`;
}
