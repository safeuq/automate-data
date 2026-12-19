#!/usr/bin/env python3
"""Extract the Automate .flo object schema from JADX-decompiled sources.

Reads the type registry (Q3/g.java) and, for every registered Q3.e class, the
reader method w0(Q3.c) of the class and its superclasses. Emits JSON with one
entry per type id: class, superclass chain and ordered fields, each with its
encoding and the version range it is present in. Anything the parser does not
understand is kept as a "manual" step with the source line, so nothing is
silently dropped.

Usage: python3 -I extract_schema.py <decompiled/sources> <out.json>
"""
import json
import os
import re
import sys

SRC = sys.argv[1]
OUT = sys.argv[2]

READS = {
    "readObject()": "object",
    "a()": "zint",
    "b()": "zlong",
    "d()": "varint",
    "readUTF()": "string",
    "i()": "string?",
    "m()": "uri",
    "readInt()": "i32",
    "readLong()": "i64",
    "readShort()": "i16",
    "readUnsignedShort()": "u16",
    "readBoolean()": "bool",
    "readFloat()": "f32",
    "readDouble()": "f64",
    "readUnsignedByte()": "u8",
    "readByte()": "i8",
}

_file_cache = {}


def read(path):
    if path not in _file_cache:
        with open(path, encoding="utf-8") as fh:
            _file_cache[path] = fh.read()
    return _file_cache[path]


def class_file(fqcn):
    """Map a fully qualified (possibly nested, '$' or '.') class to (file, simple-name path)."""
    parts = fqcn.split(".")
    # find the longest prefix that is a file
    for i in range(len(parts), 0, -1):
        path = os.path.join(SRC, *parts[:i]) + ".java"
        if os.path.exists(path):
            return path, parts[i - 1:]
    return None, None


def imports_of(text):
    imp = {}
    for m in re.finditer(r"^import ([\w.]+);", text, re.M):
        imp[m.group(1).rsplit(".", 1)[1]] = m.group(1)
    return imp


def package_of(text):
    m = re.search(r"^package ([\w.]+);", text, re.M)
    return m.group(1) if m else ""


def resolve(token, context_text):
    """Resolve a class token as written in a file to a fully qualified name."""
    token = token.strip()
    if token.endswith(".class"):
        token = token[:-6]
    imp = imports_of(context_text)
    head, _, rest = token.partition(".")
    candidates = []
    if head in imp:
        candidates.append(imp[head] + ("." + rest if rest else ""))
    candidates.append(package_of(context_text) + "." + token)
    candidates.append(token)
    for c in candidates:
        f, _ = class_file(c)
        if f:
            return c
    return candidates[0]


def find_class_body(text, names):
    """Return (header, body) of the (nested) class names[-1] inside text."""
    pos = 0
    body = text
    header = ""
    for name in names:
        m = re.search(r"((?:public |private |protected |static |final |abstract |/\* synthetic \*/ )*(?:class|interface|enum) "
                      + re.escape(name) + r"\b[^{]*)\{", body[pos:])
        if not m:
            return None, None
        header = m.group(1)
        start = pos + m.end()
        depth = 1
        i = start
        while depth and i < len(body):
            ch = body[i]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
            i += 1
        body = body[start:i - 1]
        pos = 0
    return header, body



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


def method_body(class_body, sig_regex):
    m = re.search(sig_regex + r"[^{;]*\{", class_body)
    if not m:
        return None
    i = m.end()
    depth = 1
    start = i
    while depth and i < len(class_body):
        if class_body[i] == "{":
            depth += 1
        elif class_body[i] == "}":
            depth -= 1
        i += 1
    return class_body[start:i - 1]


def field_types(class_body):
    types = {}
    for m in re.finditer(r"^\s*(?:public |private |protected |final |static |transient |volatile )*([\w.<>\[\], ?]+?) (\w+);",
                         class_body, re.M):
        types[m.group(2)] = m.group(1).strip()
    return types


def parse_reader(body):
    """Parse a w0 body into steps. Returns (steps, ok)."""
    steps = []
    stack = []  # list of conditions: ("min", N) or ("max", N) (exclusive) or ("other", text)
    ok = True
    lines = [l.strip() for l in body.split("\n")]
    lines = [l for l in lines if l and not l.startswith("/*") and not l.startswith("*") and not l.startswith("//")]
    # normalise: version aliases, wrapper reads, helper reads
    alias = None
    norm = []
    for l in lines:
        m = re.match(r"int (\w+) = cVar\.f6156x0;$", l)
        if m:
            alias = m.group(1); continue
        if alias:
            l = re.sub(r"\b" + alias + r"\b", "cVar.f6156x0", l)
        l = re.sub(r"^(\w+) > cVar\.f6156x0", r"cVar.f6156x0 < \1", l)
        l = re.sub(r"^if \((\d+) > cVar\.f6156x0\) \{$", r"if (cVar.f6156x0 < \1) {", l)
        l = re.sub(r"= new J1<>\(\(([\w.]+)\) cVar\.readObject\(\)\);$", r"= (\1) cVar.readObject();", l)
        l = re.sub(r"= S\.b\(cVar\);$", "= cVar.readObject(); /*S.b icon-uri migration < 99*/", l)
        norm.append(l)
    lines = norm
    # "if (N <= v) { ...; return; }  rest"  ==>  "if (N <= v) { ... } else { rest }"
    for k in range(len(lines)):
        m = re.match(r"if \((\d+) <= cVar\.f6156x0\) \{$", lines[k])
        if not m:
            continue
        depth, j = 1, k + 1
        while j < len(lines) and depth:
            depth += lines[j].count("{") - lines[j].count("}")
            j += 1
        if lines[j - 2] == "return;" and lines[j - 1] == "}":
            lines = lines[:j - 2] + ["} else {"] + lines[j:] + ["}"]
            break
    # trailing "if (cond) { return; } fixups..." with no further reads ==> fix-up
    for k in range(len(lines)):
        if lines[k].startswith("if (") and lines[k].endswith("{") and k + 2 < len(lines) and lines[k + 1] == "return;" \
                and lines[k + 2] == "}" and not any(re.search(r"cVar\.(?!f6156x0)", x) for x in lines[k + 3:]):
            lines = lines[:k] + ["if (fixup) {"] + lines[k + 3:] + ["}"]
            break
    i = -1
    while i + 1 < len(lines):
        i += 1
        line = lines[i]
        # a block that never touches the stream (legacy fix-up) does not change the layout
        if line.endswith("{") and not line.startswith("}") and not re.match(r"if \((?:\d+ <= cVar\.f6156x0|cVar\.f6156x0 < \d+)\) \{$", line):
            depth, j = 1, i + 1
            while j < len(lines) and depth:
                depth += lines[j].count("{") - lines[j].count("}")
                j += 1
            block = lines[i:j]
            has_else = j < len(lines) and lines[j - 1].startswith("}") and lines[j - 1].endswith("{")
            if not has_else and not any(re.search(r"cVar\.(?!f6156x0)", b) for b in block) \
                    and not any(b == "return;" for b in block):
                steps.append({"op": "fixup", "code": " ".join(block)})
                i = j - 1
                continue
        # local = (T) cVar.readX();  this.F = local;
        m = re.match(r"(?:[\w.\[\]<>]+ )?(\w+) = (?:\(([\w.\[\]<>]+)\) )?cVar\.(\w+\(\));$", line)
        if m and m.group(3) in READS and i + 1 < len(lines):
            m2 = re.match(r"this\.(\w+) = " + re.escape(m.group(1)) + r";$", lines[i + 1])
            if m2:
                line = "this.%s = %scVar.%s;" % (m2.group(1), "(%s) " % m.group(2) if m.group(2) else "", m.group(3))
                lines[i + 1] = "/*consumed*/"
        if line in ("/*consumed*/",):
            continue
        m = re.match(r"if \((\d+) <= cVar\.f6156x0\) \{$", line)
        if m:
            stack.append(("min", int(m.group(1))))
            continue
        m = re.match(r"if \(cVar\.f6156x0 < (\d+)\) \{$", line)
        if m:
            stack.append(("max", int(m.group(1))))
            continue
        m = re.match(r"if \(cVar\.f6156x0 >= (\d+)\) \{$", line)
        if m:
            stack.append(("min", int(m.group(1))))
            continue
        if line == "} else {":
            if stack and stack[-1][0] == "min":
                stack[-1] = ("max", stack[-1][1])
            elif stack and stack[-1][0] == "max":
                stack[-1] = ("min", stack[-1][1])
            elif stack:
                stack[-1] = ("other", line)
            ok = ok if stack else False
            continue
        if line.startswith("}") and line.endswith("{"):
            # } else if (...) {  /  } catch (...) {  /  } finally {
            if stack:
                stack[-1] = ("other", line)
            steps.append({"op": "manual", "code": line})
            ok = False
            continue
        if line == "}" or line == "};":
            if stack:
                stack.pop()
            continue
        if line.endswith("{"):
            stack.append(("other", line))
            steps.append({"op": "manual", "code": line})
            ok = False
            continue
        if re.match(r"^[\w.\[\]<>]+ \w+;$", line) or re.match(r"^\w+ \w+ = this;$", line):
            continue  # bare local declaration
        if "/*S.b" in line:
            line = line.split(" /*")[0]
        cond = {}
        for kind, n in stack:
            if kind == "min":
                cond["minVersion"] = max(cond.get("minVersion", 0), n)
            elif kind == "max":
                cond["maxVersion"] = min(cond.get("maxVersion", 1 << 30), n)
            else:
                cond["unknownCondition"] = True
        if line == "super.w0(cVar);":
            steps.append({"op": "super", **cond})
            continue
        # this.field = (Cast) cVar.readX();  or  this.field = cVar.readX();
        m = re.match(r"this\.(\w+) = (?:\(([\w.\[\]<>]+)\) )?(?:\([\w.\[\]<>]+\) )?cVar\.(\w+\(\));$", line)
        if m and m.group(3) in READS:
            steps.append({"op": "read", "field": m.group(1), "enc": READS[m.group(3)],
                          "cast": m.group(2), **cond})
            continue
        m = re.match(r"(?:this\.)?(\w+)\(cVar(?:, (\d+))?\);$", line)
        if m and m.group(1) not in ("w0",):
            steps.append({"op": "call", "name": m.group(1), "arg": int(m.group(2)) if m.group(2) else None, **cond})
            continue
        m = re.match(r"this\.(\w+) = (\d+) <= cVar\.f6156x0 \? (?:\(([\w.\[\]<>]+)\) )?cVar\.(\w+\(\)) : (.+);$", line)
        if m and m.group(4) in READS:
            c2 = dict(cond)
            c2["minVersion"] = max(c2.get("minVersion", 0), int(m.group(2)))
            steps.append({"op": "read", "field": m.group(1), "enc": READS[m.group(4)], "cast": m.group(3),
                          "legacyDefault": m.group(5), **c2})
            continue
        m = re.match(r"this\.(\w+) = (?:\(([\w.\[\]<>]+)\) )?cVar\.g\(this\.\w+\);$", line)
        if m:
            steps.append({"op": "read", "field": m.group(1), "enc": "objectArray", "cast": m.group(2), **cond})
            continue
        m = re.match(r"this\.(\w+) = \(([\w.]+)\) cVar\.h\(([\w.]+)\.CREATOR\);$", line)
        if m:
            steps.append({"op": "read", "field": m.group(1), "enc": "parcel", "cast": m.group(2), "parcelable": m.group(3), **cond})
            continue
        # legacy reads into locals or discarded reads
        m = re.match(r"(?:[\w.\[\]<>]+ \w+ = )?(?:\([\w.\[\]<>]+\) )?cVar\.(\w+\(\));$", line)
        if m and m.group(1) in READS:
            steps.append({"op": "read", "field": None, "enc": READS[m.group(1)], "local": line, **cond})
            if "maxVersion" not in cond:
                ok = False
            continue
        # assignments of defaults in legacy branches
        if "maxVersion" in cond and "cVar" not in line:
            steps.append({"op": "default", "code": line, **cond})
            continue
        steps.append({"op": "manual", "code": line, **cond})
        ok = False
    return steps, ok


def main():
    reg_text = read(os.path.join(SRC, "Q3", "g.java"))
    line = next(l for l in reg_text.split("\n") if "f6168a = new g(" in l)
    entries = []
    for m in re.finditer(r"new ([abc])\((\w+(?:\.\w+)*), ([\w.]+?)(?:\.class)?\)", line):
        kind, idtok, clstok = m.groups()
        entries.append((kind, idtok, clstok))
    # numeric ids written as MoreOsConstants.X need resolving
    consts = {}
    mo_file, _ = class_file("com.llamalab.android.system.MoreOsConstants")
    if mo_file:
        for c in re.finditer(r"public static final int (\w+) = (-?\d+);", read(mo_file)):
            consts["MoreOsConstants." + c.group(1)] = int(c.group(2))
    # primitive codecs (inner classes of g$d and b(...) arrays) are handled by hand in the library
    out = {"source": "Automate 1.54.0-play (versionCode 267), registry Q3.g$d", "types": []}
    stats = {"total": 0, "auto": 0, "manual": 0}
    class_cache = {}

    def load_class(fqcn):
        if fqcn in class_cache:
            return class_cache[fqcn]
        f, names = class_file(fqcn)
        info = {"class": fqcn, "file": None}
        if f:
            text = read(f)
            header, body = find_class_body(text, names)
            info["file"] = os.path.relpath(f, SRC)
            if body is not None:
                sm = re.search(r"extends ([\w.]+)", header)
                info["extends"] = resolve(sm.group(1), text) if sm else None
                body = strip_nested(body)
                info["fieldTypes"] = field_types(body)
                w0 = method_body(body, r"void w0\(Q3\.c cVar\)")
                if w0 is None:
                    w0 = method_body(body, r"void w0\(Q3\.c \w+\)")
                if w0 is not None:
                    info["steps"], info["ok"] = parse_reader(w0)
                else:
                    info["steps"], info["ok"] = None, True
        class_cache[fqcn] = info
        return info

    for kind, idtok, clstok in entries:
        tid = int(idtok) if idtok.lstrip("-").isdigit() else consts.get(idtok)
        if kind != "a":
            out["types"].append({"id": tid, "codec": "array" if kind == "b" else "singleton", "token": clstok})
            continue
        fq = resolve(clstok, reg_text)
        chain = []
        c = fq
        seen = set()
        while c and c not in seen and not c.startswith("java.") and not c.startswith("android."):
            seen.add(c)
            info = load_class(c)
            if info.get("file") is None:
                break
            chain.append(info)
            c = info.get("extends")
        # flatten fields
        fields = []
        ok = True

        def expand(idx):
            nonlocal ok
            if idx >= len(chain):
                return
            info = chain[idx]
            steps = info.get("steps")
            if steps is None:
                expand(idx + 1)  # inherits w0
                return
            ok = ok and info.get("ok", True)
            for s in steps:
                if s["op"] == "super":
                    expand(idx + 1)
                elif s["op"] == "call":
                    expand_call(idx, s)
                else:
                    s2 = dict(s)
                    s2["declaredIn"] = info["class"]
                    if s2.get("field"):
                        t = None
                        for ci in chain[idx:]:
                            t = ci.get("fieldTypes", {}).get(s2["field"])
                            if t:
                                break
                        s2["type"] = t
                    fields.append(s2)

        def expand_call(idx, s):
            nonlocal ok
            name, arg = s["name"], s["arg"]
            sig = r"void " + name + r"\(Q3\.c cVar" + (r", int (\w+)\)" if arg is not None else r"\)")
            # virtual dispatch: most-derived declaration wins, but a helper that calls super
            # refers to the super of its declaring class
            for j in range(0, len(chain)):
                info = chain[j]
                f, names = class_file(info["class"])
                _, body = find_class_body(read(f), names)
                body = strip_nested(body)
                m = re.search(sig, body)
                if not m:
                    continue
                mb = method_body(body, sig)
                if arg is not None:
                    mb = re.sub(r"\b" + m.group(1) + r"\b", str(arg), mb)
                steps2, ok2 = parse_reader(mb)
                ok = ok and ok2
                base = {k: v for k, v in s.items() if k in ("minVersion", "maxVersion")}
                sub = chain[j:]
                saved = chain_view[0]
                chain_view[0] = j
                for st in steps2:
                    st = {**base, **st}
                    if st["op"] == "super":
                        expand(j + 1)
                    elif st["op"] == "call":
                        expand_call(0, st)
                    else:
                        st["declaredIn"] = info["class"] + "#" + name
                        if st.get("field"):
                            for ci in chain:
                                t = ci.get("fieldTypes", {}).get(st["field"])
                                if t:
                                    st["type"] = t
                                    break
                        fields.append(st)
                chain_view[0] = saved
                return
            fields.append({"op": "manual", "code": name + "(cVar)", **s})
            ok = False

        chain_view = [0]
        expand(0)
        stats["total"] += 1
        stats["auto" if ok else "manual"] += 1
        out["types"].append({
            "id": tid,
            "codec": "object",
            "class": fq,
            "simpleName": fq.rsplit(".", 1)[1],
            "chain": [c["class"] for c in chain],
            "auto": ok,
            "fields": fields,
        })
    out["stats"] = stats
    with open(OUT, "w") as fh:
        json.dump(out, fh, indent=1)
    print(json.dumps(stats))
    bad = [t for t in out["types"] if t.get("codec") == "object" and not t["auto"]]
    for t in bad:
        reasons = [f.get("code") or f.get("local") for f in t["fields"] if f["op"] in ("manual",) or f.get("local") or f.get("unknownCondition")]
        print(t["id"], t["simpleName"], "|", "; ".join(r for r in reasons if r)[:160])


main()
