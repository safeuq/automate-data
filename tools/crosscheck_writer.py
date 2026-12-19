#!/usr/bin/env python3
"""Cross-check: for each class in schema/types.json, compare the field order its own
writer S(Q3.d) emits at version 115 with the reader fields extracted for that class."""
import json, os, re, sys
SRC, SCHEMA = sys.argv[1], sys.argv[2]
d = json.load(open(SCHEMA))

def cls_body(fq):
    parts = fq.split(".")
    for i in range(len(parts), 0, -1):
        p = os.path.join(SRC, *parts[:i]) + ".java"
        if os.path.exists(p):
            t = open(p).read(); names = parts[i-1:]; break
    else:
        return None
    body = t
    for n in names:
        m = re.search(r"(?:class|interface|enum) " + re.escape(n) + r"\b[^{]*\{", body)
        if not m: return None
        k = m.end(); dep = 1
        while dep: dep += {"{": 1, "}": -1}.get(body[k], 0); k += 1
        body = body[m.end():k-1]
    return strip_nested(body)


def strip_nested(body):
    """Remove bodies of nested classes so method lookup only sees the class's own members."""
    out, i, n = [], 0, len(body)
    pat = re.compile(r"(?:public |private |protected |static |final |abstract |/\* synthetic \*/ )*(?:class|interface|enum) \w+[^{;]*\{")
    while i < n:
        m = pat.search(body, i)
        if not m:
            out.append(body[i:]); break
        out.append(body[i:m.start()])
        k, d = m.end(), 1
        while d and k < n:
            d += {"{": 1, "}": -1}.get(body[k], 0); k += 1
        i = k
    return "".join(out)


def method(body, sig):
    m = re.search(sig + r"[^{;]*\{", body)
    if not m: return None
    k = m.end(); dep = 1
    while dep: dep += {"{": 1, "}": -1}.get(body[k], 0); k += 1
    return body[m.end():k-1]

def writer_fields(body):
    out = []
    lines = [l.strip() for l in body.split("\n") if l.strip()]
    skip = 0
    for l in lines:
        if re.match(r"if \(\d+ > dVar\.f6160Z\)", l):  # legacy-only branch
            skip += 1; continue
        if skip:
            skip += l.count("{") - l.count("}")
            if l == "}": skip -= 0
            continue
        m = re.match(r"dVar\.(\w+)\(\(?\w*\)? ?this\.(\w+)(?:\)|\.\w+\(\)\)| \?.*\));$", l)
        if m: out.append(m.group(2)); continue
        m = re.match(r"(?:this\.)?(\w+)\(dVar(?:, \d+)?\);$", l)
        if m and m.group(1) != "S": out.append("<" + m.group(1) + ">")
        elif l.startswith("super.S"): out.append("<super>")
    return out

mism = 0; checked = 0
for t in d["types"]:
    if t.get("codec") != "object" or not t["auto"]: continue
    fq = t["class"]
    body = cls_body(fq)
    if body is None: continue
    S = method(body, r"void S\(Q3\.d dVar\)")
    if S is None: continue
    wf = [f for f in writer_fields(S) if not f.startswith("<")]
    rf = [f["field"] for f in t["fields"] if f.get("declaredIn", "").split("#")[0] == fq
          and f["op"] == "read" and f.get("field") and "maxVersion" not in f
          and f.get("minVersion", 0) <= 115]
    checked += 1
    if wf != rf:
        mism += 1
        print(t["id"], t["simpleName"], "\n   W:", wf, "\n   R:", rf)
print("checked", checked, "mismatches", mism)
