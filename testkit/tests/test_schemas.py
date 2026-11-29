import json

import pytest
import yaml
from conftest import SPECS
from jsonschema import Draft202012Validator

SCHEMAS = SPECS / "schemas"
OPENAPI = yaml.safe_load((SCHEMAS / "live-control.openapi.yaml").read_text())
STATE = {"revision": 3, "updatedAtUnixMs": None, "properties": {"k": "v"}, "virtualUsers": 50,
         "throughputRps": None, "paused": False, "files": []}


def openapi(name):
    return {**OPENAPI, "$ref": f"#/components/schemas/{name}"}


def file(name):
    return json.loads((SCHEMAS / name).read_text())


@pytest.mark.parametrize("schema,good,bad", [
    (openapi("State"), STATE, {**STATE, "revision": "3"}),
    (openapi("StatePatch"), {"virtualUsers": 50, "properties": {"a": None}}, {"virtualUser": 1}),
    (openapi("Error"), {"error": "invalid_body", "detail": "x"}, {"detail": "x"}),
    (file("runtime-state.schema.json"), {**STATE, "future": 1}, {**STATE, "paused": "no"}),
    (file("oauth2-token.schema.json"),
     {"schemaVersion": "1.0.0", "accessToken": "a", "tokenType": "Bearer"},
     {"schemaVersion": "2.0.0", "accessToken": "a", "tokenType": "Bearer"}),
])
def test_good_and_bad_samples(schema, good, bad):
    Draft202012Validator.check_schema(schema)
    validator = Draft202012Validator(schema)
    validator.validate(good)
    assert not validator.is_valid(bad)


def test_versions():
    assert OPENAPI["info"]["version"] == "1.0.0"
    for name in ("runtime-state.schema.json", "oauth2-token.schema.json"):
        assert "1.0.0" in file(name)["$comment"]
