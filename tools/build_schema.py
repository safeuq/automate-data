#!/usr/bin/env python3
"""Merge schema/types.json (extracted) with schema/overrides.json (hand-written)
into schema/flo-schema.json, the single schema the checker and the Kotlin
generator consume. Fails if any block type is still incomplete."""
import json, sys

base = json.load(open(sys.argv[1]))
ov = json.load(open(sys.argv[2]))
ren = ov["renameFields"]


def bad(f):
    return (f["op"] not in ("read", "fixup", "default")
            or (f.get("local") and "maxVersion" not in f)
            or f.get("unknownCondition")
            or (f["op"] == "read" and f.get("field") is None and "maxVersion" not in f))


out_types, problems = [], []
for t in base["types"]:
    t = dict(t)
    o = ov["types"].get(str(t.get("id")), {})
    if t.get("codec") == "object":
        fields = t["fields"]
        if "fields" in o:
            fields = o["fields"]
        elif "replaceManual" in o:
            idx = [i for i, f in enumerate(fields) if bad(f)]
            if not idx:
                problems.append("%s: override but nothing manual" % t["id"])
            else:
                fields = fields[:idx[0]] + o["replaceManual"] + fields[idx[-1] + 1:]
        if "dropMaxVersion" in o:
            fields = [f for f in fields if f.get("maxVersion") != o["dropMaxVersion"]]
        fields = [dict(f, field=ren.get(f.get("field"), f.get("field"))) for f in fields]
        t["fields"] = [f for f in fields if f["op"] == "read"]
        t["migrations"] = [f for f in fields if f["op"] in ("fixup", "default")]
        for k in ("builtin", "notInFlows"):
            if k in o:
                t[k] = o[k]
        names = [f["field"] for f in fields if f["op"] == "read" and f.get("field")]
        dups = sorted({n for n in names if names.count(n) > 1})
        if dups and not o.get("builtin"):
            problems.append("%s %s duplicate fields %s" % (t["id"], t["simpleName"], dups))
        t["complete"] = bool(o.get("builtin") or o.get("notInFlows") or not any(bad(f) for f in fields))
        if not t["complete"]:
            problems.append("%s %s incomplete" % (t["id"], t["simpleName"]))
        t.pop("auto", None)
    out_types.append(t)
json.dump({"source": base["source"], "currentVersion": 115, "magic": "0x4C41466C", "types": out_types},
          open(sys.argv[3], "w"), indent=1)
print("types:", len(out_types), "problems:", len(problems))
for p in problems:
    print("  ", p)
sys.exit(1 if problems else 0)
