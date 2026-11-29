"""Validate the responses and files saved by GatlingProcessIT against specs/schemas.

Usage: validate_contract.py <specs/schemas dir> <target/contract dir>
"""
import json
import pathlib
import sys

import yaml
from jsonschema import Draft202012Validator

schemas, contract = (pathlib.Path(p) for p in sys.argv[1:3])
api = yaml.safe_load((schemas / "live-control.openapi.yaml").read_text())["components"]["schemas"]
runtime = json.loads((schemas / "runtime-state.schema.json").read_text())

checked = {}
for prefix, schema in (
    ("state-", api["State"]),
    ("patch-", api["StatePatch"]),
    ("error-", api["Error"]),
    ("runtime-", runtime),
):
    files = sorted(contract.glob(prefix + "*.json"))
    if not files:
        sys.exit(f"no {prefix}*.json in {contract}")
    for file in files:
        Draft202012Validator(schema).validate(json.loads(file.read_text()))
    checked[prefix.rstrip("-")] = len(files)
print("contract ok:", checked)
