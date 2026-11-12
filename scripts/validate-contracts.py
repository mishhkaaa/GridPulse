#!/usr/bin/env python3
"""Validate GridPulse contracts. Used locally and in CI (.github/workflows/ci.yml).

Checks
  1. every docs/contracts/events/examples/*.json validates against its schema (JSON Schema 2020-12)
  2. every schema has an example and vice versa
  3. every OpenAPI spec under docs/contracts/openapi is a valid OpenAPI document
  4. every relative Markdown link in the repo resolves to an existing file
  5. every event type in the schemas appears in docs/contracts/event-catalog.md

Requires: pip install jsonschema openapi-spec-validator pyyaml
Exit code 0 = all good, 1 = at least one failure.
"""
import json, re, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
errors: list[str] = []


def check_events():
    from jsonschema import Draft202012Validator, FormatChecker
    sdir = ROOT / "docs/contracts/events/schemas"
    edir = ROOT / "docs/contracts/events/examples"
    schemas = {p.name.replace(".schema.json", ""): p for p in sdir.glob("*.schema.json")}
    examples = {p.name.replace(".example.json", ""): p for p in edir.glob("*.example.json")}
    for name in sorted(set(schemas) ^ set(examples)):
        errors.append(f"events: '{name}' has a schema or an example but not both")
    for name, sp in sorted(schemas.items()):
        schema = json.loads(sp.read_text(encoding="utf-8"))
        Draft202012Validator.check_schema(schema)
        if name in examples:
            doc = json.loads(examples[name].read_text(encoding="utf-8"))
            v = Draft202012Validator(schema, format_checker=FormatChecker())
            for err in v.iter_errors(doc):
                errors.append(f"events: {name}: {'/'.join(map(str, err.absolute_path))}: {err.message}")
    catalog = (ROOT / "docs/contracts/event-catalog.md").read_text(encoding="utf-8")
    for name in schemas:
        etype = name.rsplit(".v", 1)[0]
        if f"`{etype}`" not in catalog:
            errors.append(f"events: {etype} missing from event-catalog.md")
    print(f"events: {len(schemas)} schemas, {len(examples)} examples checked")


def check_openapi():
    import yaml
    from openapi_spec_validator import validate
    odir = ROOT / "docs/contracts/openapi"
    specs = sorted(odir.glob("*.yaml"))
    for p in specs:
        try:
            validate(yaml.safe_load(p.read_text(encoding="utf-8")), base_uri=p.resolve().as_uri())
        except Exception as e:  # noqa: BLE001
            errors.append(f"openapi: {p.name}: {str(e).splitlines()[0]}")
    print(f"openapi: {len(specs)} specs checked")


def check_simulator():
    from jsonschema import Draft202012Validator
    d = ROOT / "docs/contracts/simulator"
    schema = json.loads((d / "scenario.schema.json").read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(schema)
    Draft202012Validator.check_schema(json.loads((d / "run-summary.schema.json").read_text(encoding="utf-8")))
    n = 0
    for ex in sorted(d.glob("scenario*.example.json")) + sorted((ROOT / "simulator/scenarios").glob("*.json")):
        n += 1
        for err in Draft202012Validator(schema).iter_errors(json.loads(ex.read_text(encoding="utf-8"))):
            errors.append(f"simulator: {ex.name}: {'/'.join(map(str, err.absolute_path))}: {err.message}")
    print(f"simulator: schemas ok, {n} scenario files checked")


LINK = re.compile(r"\[[^\]]*\]\(([^)\s]+)\)")


def check_links():
    n = 0
    for md in ROOT.rglob("*.md"):
        if any(part in {"node_modules", ".git", "target"} for part in md.parts):
            continue
        text = re.sub(r"```.*?```", "", md.read_text(encoding="utf-8"), flags=re.S)
        for target in LINK.findall(text):
            if re.match(r"^(https?:|mailto:|#)", target):
                continue
            path = target.split("#", 1)[0]
            if not path:
                continue
            n += 1
            if not (md.parent / path).resolve().exists():
                errors.append(f"links: {md.relative_to(ROOT)} -> {target} does not exist")
    print(f"links: {n} relative links checked")


if __name__ == "__main__":
    for fn in (check_events, check_openapi, check_simulator, check_links):
        try:
            fn()
        except ImportError as e:
            errors.append(f"missing python dependency for {fn.__name__}: {e}")
    if errors:
        print("\nFAILED:")
        print("\n".join(" - " + e for e in errors))
        sys.exit(1)
    print("OK")
