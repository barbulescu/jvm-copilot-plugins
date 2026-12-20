#!/usr/bin/env python3
"""Check that the marketplace catalog, plugin manifests and skills agree."""
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NAME = re.compile(r"[a-z0-9]+(-[a-z0-9]+)*")
errors = []


def check(ok, message):
    if not ok:
        errors.append(message)


def valid_name(name):
    return isinstance(name, str) and len(name) <= 64 and NAME.fullmatch(name)


catalog = json.loads((ROOT / ".github/plugin/marketplace.json").read_text("utf-8"))
check(valid_name(catalog.get("name")), "marketplace: invalid name")
check(catalog.get("owner", {}).get("name"), "marketplace: owner.name is missing")

names = [p.get("name") for p in catalog["plugins"]]
check(len(names) == len(set(names)), "marketplace: duplicate plugin names")

listed = set()
for entry in catalog["plugins"]:
    name, source = entry.get("name"), entry.get("source")
    check(valid_name(name), f"{name}: invalid name")
    check(0 < len(entry.get("description", "")) <= 1024, f"{name}: description must be 1-1024 characters")
    if not isinstance(source, str):
        errors.append(f"{name}: source must be a path in this repository")
        continue
    plugin = (ROOT / source).resolve()
    listed.add(plugin)
    manifest_file = plugin / "plugin.json"
    if not manifest_file.is_file():
        errors.append(f"{name}: {source}/plugin.json is missing")
        continue
    manifest = json.loads(manifest_file.read_text("utf-8"))
    for field in ("name", "version", "description"):
        check(manifest.get(field) == entry.get(field), f"{name}: {field} differs between marketplace.json and plugin.json")
    skills = [d for d in (plugin / "skills").glob("*") if d.is_dir()]
    check(skills, f"{name}: no skills found")
    for skill in skills:
        skill_file = skill / "SKILL.md"
        text = skill_file.read_text("utf-8") if skill_file.is_file() else ""
        front = re.match(r"---\n(.*?)\n---\n", text, re.S)
        fields = dict(re.findall(r"^(\w+):[ \t]*(.+)$", front[1], re.M)) if front else {}
        check(fields.get("name") == skill.name, f"{name}: SKILL.md name must match its folder '{skill.name}'")
        check(0 < len(fields.get("description", "")) <= 1024, f"{name}/{skill.name}: description must be 1-1024 characters")

for folder in (ROOT / "plugins").iterdir():
    if folder.is_dir():
        check(folder.resolve() in listed, f"plugins/{folder.name} is not listed in marketplace.json")

if errors:
    sys.exit("\n".join(errors))
print(f"OK: {len(names)} plugins")
