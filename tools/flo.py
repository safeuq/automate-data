#!/usr/bin/env python3
"""Reference reader/writer for Automate .flo files, driven by schema/types.json.

Purpose: validate the reverse-engineered format against real exports before the
Kotlin library is written. Not a product.

    python3 -I tools/flo.py dump  FILE.flo [--schema schema/types.json]   # JSON to stdout
    python3 -I tools/flo.py check FILE.flo ...                             # parse + byte-exact round trip

Model: every object is {"$t": typeId, "$n": name, ...fields}; back-references are
{"$ref": k}. Reading keeps an exact record of which occurrence was a back-ref so
writing reproduces the original bytes.
"""
import io
import json
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
MAGIC = 0x4C41466C
CURRENT_VERSION = 115

CONVERSION_TYPES = ["Boolean", "BooleanArray", "Byte", "ByteArray", "Char", "CharArray", "Double", "DoubleArray",
                    "Float", "FloatArray", "Int", "IntArray", "IntList", "Long", "LongArray", "Short", "ShortArray",
                    "String", "StringArray", "StringList", "CharSequence", "CharSequenceArray", "CharSequenceList",
                    "Bundle", "BundleArray", "BundleList", "Uri", "UriArray", "UriList", "ComponentName",
                    "ComponentNameArray", "ComponentNameList", "Intent", "IntentArray", "IntentList", "Rect", "Uuid"]

BINARY_OPS = {110: "+", 111: "&&", 112: "&", 114: "<<", 115: ">>", 116: ">>>", 117: "|", 118: "^", 119: "++",
              121: "/", 122: "=", 123: ">=", 124: ">", 127: "<=", 128: "<", 129: "%", 130: "*", 135: "!=",
              136: "||", 137: "[]", 138: "-", 141: "//"}
UNARY_OPS = {113: "~", 125: "()", 126: "#", 131: "neg", 134: "!", 139: "pos", 140: "++"}
CONSTANTS = {103: "null", 200: "Infinity", 201: "NaN", 202: "Now", 203: "Pi"}
# primitive/boxed codecs (Q3.g$d)
PRIM = {1: "Boolean", 2: "Boolean[]", 3: "boolean[]", 4: "Byte", 5: "Byte[]", 6: "byte[]", 7: "Character",
        8: "Character[]", 9: "char[]", 10: "Double", 11: "Double[]", 12: "double[]", 13: "Float", 14: "Float[]",
        15: "float[]", 16: "Integer", 17: "Integer[]", 18: "int[]", 19: "Long", 20: "Long[]", 21: "long[]",
        22: "Short", 23: "Short[]", 24: "short[]", 25: "String", 26: "String[]", 27: "Object[]",
        30: "boolean[][]", 31: "byte[][]", 32: "char[][]", 33: "double[][]", 34: "float[][]", 35: "int[][]",
        36: "long[][]", 37: "short[][]", 40: "BigInt", 41: "BigInt[]"}
OBJECT_ARRAYS = {2, 5, 8, 11, 14, 17, 20, 23, 26, 27, 30, 31, 32, 33, 34, 35, 36, 37, 41}


class FloError(Exception):
    pass


# ---------------------------------------------------------------- primitives
class In:
    def __init__(self, data):
        self.b = data
        self.p = 0
        self.version = 0
        self.long_utf = False
        self.table = []  # back-reference table

    def u8(self):
        if self.p >= len(self.b):
            raise FloError("EOF at %d" % self.p)
        v = self.b[self.p]
        self.p += 1
        return v

    def take(self, n):
        if self.p + n > len(self.b):
            raise FloError("EOF reading %d bytes at %d" % (n, self.p))
        v = self.b[self.p:self.p + n]
        self.p += n
        return v

    def varint(self):
        r = s = 0
        while True:
            x = self.u8()
            if not x & 0x80:
                return (r | (x << s)) & 0xFFFFFFFF if s < 35 else r | (x << s)
            r |= (x & 0x7F) << s
            s += 7
            if s > 35:
                raise FloError("varint too long")

    def varint_signed32(self):
        v = self.varint() & 0xFFFFFFFF
        return v - (1 << 32) if v & 0x80000000 else v

    def zint(self):
        v = self.varint() & 0xFFFFFFFF
        r = (v >> 1) ^ -(v & 1)
        return r

    def zlong(self):
        r = s = 0
        while True:
            x = self.u8()
            r |= (x & 0x7F) << s
            if not x & 0x80:
                break
            s += 7
            if s > 63:
                raise FloError("varlong too long")
        r &= (1 << 64) - 1
        return (r >> 1) ^ -(r & 1)

    def i16(self): return struct.unpack(">h", self.take(2))[0]
    def u16(self): return struct.unpack(">H", self.take(2))[0]
    def i32(self): return struct.unpack(">i", self.take(4))[0]
    def i64(self): return struct.unpack(">q", self.take(8))[0]
    def f32(self): return struct.unpack(">f", self.take(4))[0]
    def f64(self): return struct.unpack(">d", self.take(8))[0]
    def bool(self): return self.u8() != 0

    def utf(self):
        n = self.varint() if self.long_utf else self.u16()
        raw = self.take(n)
        return decode_mutf8(raw)


class Out:
    def __init__(self, version=CURRENT_VERSION):
        self.b = bytearray()
        self.version = version
        self.long_utf = version >= 35

    def u8(self, v): self.b.append(v & 0xFF)

    def varint(self, v):
        v &= 0xFFFFFFFF
        while v & ~0x7F:
            self.b.append((v & 0x7F) | 0x80)
            v >>= 7
        self.b.append(v)

    def zint(self, v): self.varint(((v << 1) ^ (v >> 31)) & 0xFFFFFFFF)

    def zlong(self, v):
        v = ((v << 1) ^ (v >> 63)) & ((1 << 64) - 1)
        while v & ~0x7F:
            self.b.append((v & 0x7F) | 0x80)
            v >>= 7
        self.b.append(v)

    def i16(self, v): self.b += struct.pack(">h", v)
    def u16(self, v): self.b += struct.pack(">H", v)
    def i32(self, v): self.b += struct.pack(">i", v)
    def i64(self, v): self.b += struct.pack(">q", v)
    def f32(self, v): self.b += struct.pack(">f", v)
    def f64(self, v): self.b += struct.pack(">d", v)
    def bool(self, v): self.u8(1 if v else 0)

    def utf(self, s):
        raw = encode_mutf8(s)
        if self.long_utf:
            self.varint(len(raw))
        else:
            self.u16(len(raw))
        self.b += raw


def decode_mutf8(raw):
    out = []
    i = 0
    n = len(raw)
    while i < n:
        c = raw[i]
        if c < 0x80:
            out.append(c); i += 1
        elif c & 0xE0 == 0xC0:
            out.append(((c & 0x1F) << 6) | (raw[i + 1] & 0x3F)); i += 2
        elif c & 0xF0 == 0xE0:
            out.append(((c & 0x0F) << 12) | ((raw[i + 1] & 0x3F) << 6) | (raw[i + 2] & 0x3F)); i += 3
        else:
            raise FloError("bad modified UTF-8 byte")
    # UTF-16 code units -> str (surrogate pairs recombined)
    return struct.pack("<%dH" % len(out), *out).decode("utf-16-le", "surrogatepass")


def encode_mutf8(s):
    units = struct.unpack("<%dH" % (len(s.encode("utf-16-le", "surrogatepass")) // 2),
                          s.encode("utf-16-le", "surrogatepass"))
    out = bytearray()
    for u in units:
        if 0 < u < 0x80:
            out.append(u)
        elif u < 0x800:
            out += bytes([0xC0 | (u >> 6), 0x80 | (u & 0x3F)])
        else:
            out += bytes([0xE0 | (u >> 12), 0x80 | ((u >> 6) & 0x3F), 0x80 | (u & 0x3F)])
    return bytes(out)


# ---------------------------------------------------------------- schema
class Schema:
    def __init__(self, path):
        d = json.load(open(path))
        self.types = {}
        for t in d["types"]:
            if t.get("codec") == "object" and t.get("id") is not None and not t.get("builtin"):
                self.types[t["id"]] = t

    def name(self, tid):
        if tid in self.types:
            return self.types[tid]["simpleName"]
        return PRIM.get(tid) or CONSTANTS.get(tid) or "?%d" % tid


def present(step, v):
    return step.get("minVersion", 0) <= v < step.get("maxVersion", 1 << 30)


# ---------------------------------------------------------------- reading
class Reader:
    def __init__(self, schema, data):
        self.s = schema
        self.i = In(data)

    def read_file(self):
        i = self.i
        magic = i.i32() & 0xFFFFFFFF
        if magic != MAGIC:
            raise FloError("bad magic 0x%08x" % magic)
        i.version = i.u16()
        i.long_utf = i.version >= 35
        next_id = i.zlong()
        n = i.varint()
        stmts = [self.obj() for _ in range(n)]
        if i.p != len(i.b):
            raise FloError("trailing %d bytes at %d" % (len(i.b) - i.p, i.p))
        return {"version": i.version, "nextId": next_id, "statements": stmts}

    def register(self, o):
        self.i.table.append(o)
        return o

    def obj(self):
        i = self.i
        tag = i.zint()
        if tag == 0:
            return None
        if tag < 0:
            k = -tag
            if k > len(i.table):
                raise FloError("illegal back-reference %d at %d" % (k, i.p))
            return {"$ref": k}
        at = i.p
        try:
            return self.body(tag)
        except FloError as e:
            raise FloError("%s\n  in %s (type %d) starting at %d" % (e, self.s.name(tag), tag, at)) from None

    def body(self, t):
        i = self.i
        o = {"$t": t, "$n": self.s.name(t)}
        # constants
        if t in CONSTANTS:
            self.register(o); return o
        # primitives
        if t < 100:
            return self.prim(t, o)
        self.register(o)  # Q3.e objects are registered before their body
        if t in (100, 101, 104):
            o["value"] = i.f64(); return o
        if t in (102, 106):
            o["value"] = i.utf(); return o
        if t in (107, 108, 109):
            o["value"] = self.bigint(); return o
        if t == 105:
            n = i.varint()
            o["parts"] = [i.utf() for _ in range(n)]
            o["exprs"] = [self.obj() for _ in range(n - 1)]
            o["flags"] = list(i.take((n - 1) // 8 + 1))
            return o
        if t in BINARY_OPS:
            o["op"] = BINARY_OPS[t]; o["a"] = self.obj(); o["b"] = self.obj(); return o
        if t in UNARY_OPS:
            o["op"] = UNARY_OPS[t]; o["a"] = self.obj(); return o
        if t == 120:
            o["cond"] = self.obj(); o["then"] = self.obj(); o["else"] = self.obj(); return o
        if t == 132:
            n = i.varint(); o["items"] = [self.obj() for _ in range(n)]; return o
        if t == 133:
            n = i.varint()
            o["entries"] = [{"key": self.obj(), "value": self.obj(), "as": self.conv()} for _ in range(n)]
            return o
        if t in self.s.types:
            return self.schema_object(t, o)
        raise FloError("unknown type %d at %d" % (t, i.p))

    def conv(self):
        k = self.i.zint()
        return CONVERSION_TYPES[k] if 0 <= k < len(CONVERSION_TYPES) else None

    def bigint(self):
        k = self.i.zint()
        return {"sign": (k > 0) - (k < 0), "words": [self.i.i32() for _ in range(abs(k))]}

    def prim(self, t, o):
        i = self.i
        if t in OBJECT_ARRAYS:
            self.register(o)
            n = i.varint(); o["items"] = [self.obj() for _ in range(n)]; return o
        rd = {1: i.bool, 4: lambda: i.u8(), 7: i.i16, 10: i.f64, 13: i.f32, 16: i.zint, 19: i.zlong, 22: i.i16,
              25: i.utf}
        arr = {3: i.bool, 6: i.u8, 9: i.i16, 12: i.f64, 15: i.f32, 18: i.zint, 21: i.zlong, 24: i.i16}
        if t in rd:
            o["value"] = rd[t]()
        elif t in arr:
            n = i.varint(); o["value"] = [arr[t]() for _ in range(n)]
        elif t == 40:
            o["value"] = self.bigint()
        else:
            raise FloError("unsupported primitive %d" % t)
        self.register(o)
        return o

    # ---- schema-driven objects
    def schema_object(self, t, o):
        ty = self.s.types[t]
        hand = HAND.get(t)
        if hand:
            hand(self, o)
            return o
        if ty.get("builtin") or ty.get("notInFlows") or not ty["complete"]:
            raise FloError("no codec for %s (%d)" % (ty["simpleName"], t))
        self.fields(ty["fields"], o)
        return o

    def fields(self, steps, o):
        v = self.i.version
        for st in steps:
            if st["op"] != "read" or not present(st, v):
                continue
            key = st["field"] or ("_legacy%d" % len(o))
            o[key] = self.read_enc(st["enc"])

    def read_enc(self, enc):
        i = self.i
        if enc == "conversionType":
            return self.conv()
        if enc in ("pluginConfig", "pluginSettingConfig"):
            o = {"package": i.utf(), "className": i.utf()}
            n = i.varint(); o["bundle"] = i.take(n).hex() if n else None
            o["blurb"] = i.utf()
            n = i.varint(); o["relevantKeys"] = [i.utf() for _ in range(n)]
            n = i.varint(); o["outputs"] = [{"name": i.utf(), "label": i.utf(), "variable": self.obj()} for _ in range(n)]
            o["flag"] = i.bool()
            if enc == "pluginSettingConfig":
                o["timeout"] = i.zint()
                if i.version >= 84:
                    o["flag2"] = i.bool()
            return o
        if enc == "floatMatrix":
            r_, c_ = i.varint(), i.varint()
            return {"rows": r_, "cols": c_, "values": [i.f32() for _ in range(r_ * c_)]}
        if enc == "object":
            return self.obj()
        if enc == "objectArray":
            n = i.varint(); return [self.obj() for _ in range(n)]
        if enc == "parcel":
            n = i.varint(); return {"$parcel": i.take(n).hex()} if n else None
        f = {"zint": i.zint, "zlong": i.zlong, "varint": i.varint, "string": i.utf, "string?": i.utf, "uri": i.utf,
             "i32": i.i32, "i64": i.i64, "i16": i.i16, "u16": i.u16, "bool": i.bool, "f32": i.f32, "f64": i.f64,
             "u8": i.u8, "i8": i.u8}[enc]
        return f()


# ---------------------------------------------------------------- hand codecs (layout at any version)
def _v(r): return r.i.version


def _base(r, o, kind):
    """Common statement prefixes."""
    o["id"] = r.i.zlong(); o["x"] = r.i.zint(); o["y"] = r.i.zint()


def hand_variadic(r, o):
    if _v(r) >= 47:
        n = r.i.varint(); o["args"] = [r.obj() for _ in range(n)]
    else:
        o["args"] = [r.obj(), r.obj()]


def hand_array(r, o):
    n = r.i.varint(); o["items"] = [r.obj() for _ in range(n)]


def hand_dict(r, o):
    n = r.i.varint()
    o["entries"] = [{"key": r.i.utf(), "value": r.obj(), "as": r.conv()} for _ in range(n)]


def hand_urldecode(r, o):
    o["a"] = r.obj()
    if _v(r) >= 109:
        o["b"] = r.obj(); o["c"] = r.obj()
    else:
        o["c"] = r.obj()


HAND = {323: hand_variadic, 326: hand_variadic, 368: hand_variadic, 369: hand_variadic, 391: hand_variadic,
        397: hand_variadic, 28: hand_array, 29: hand_dict, 352: hand_urldecode}


class Writer:
    """Mirror of Reader: writes the read model back in the same version."""
    def __init__(self, schema, version):
        self.s = schema
        self.o = Out(version)

    def write_file(self, flow):
        o = self.o
        o.i32(MAGIC - (1 << 32) if MAGIC >= 1 << 31 else MAGIC)
        o.u16(flow["version"])
        o.zlong(flow["nextId"])
        o.varint(len(flow["statements"]))
        for st in flow["statements"]:
            self.obj(st)
        return bytes(o.b)

    def obj(self, x):
        o = self.o
        if x is None:
            o.zint(0); return
        if "$ref" in x:
            o.zint(-x["$ref"]); return
        t = x["$t"]
        o.zint(t)
        if t in CONSTANTS:
            return
        if t < 100:
            return self.prim(t, x)
        if t in (100, 101, 104):
            o.f64(x["value"]); return
        if t in (102, 106):
            o.utf(x["value"]); return
        if t in (107, 108, 109):
            return self.bigint(x["value"])
        if t == 105:
            o.varint(len(x["parts"]))
            for p_ in x["parts"]: o.utf(p_)
            for e in x["exprs"]: self.obj(e)
            for b_ in x["flags"]: o.u8(b_)
            return
        if t in BINARY_OPS:
            self.obj(x["a"]); self.obj(x["b"]); return
        if t in UNARY_OPS:
            self.obj(x["a"]); return
        if t == 120:
            self.obj(x["cond"]); self.obj(x["then"]); self.obj(x["else"]); return
        if t == 132:
            o.varint(len(x["items"]))
            for e in x["items"]: self.obj(e)
            return
        if t == 133:
            o.varint(len(x["entries"]))
            for e in x["entries"]:
                self.obj(e["key"]); self.obj(e["value"]); self.conv(e["as"])
            return
        if t in (323, 326, 368, 369, 391, 397):
            if o.version >= 47: o.varint(len(x["args"]))
            for e in x["args"]: self.obj(e)
            return
        if t == 28:
            o.varint(len(x["items"]))
            for e in x["items"]: self.obj(e)
            return
        if t == 29:
            o.varint(len(x["entries"]))
            for e in x["entries"]:
                o.utf(e["key"]); self.obj(e["value"]); self.conv(e["as"])
            return
        if t == 352:
            self.obj(x["a"])
            if o.version >= 109: self.obj(x["b"])
            self.obj(x["c"]); return
        ty = self.s.types[t]
        v = o.version
        for st in ty["fields"]:
            if present(st, v):
                key = st["field"] or None
                self.enc(st["enc"], x.get(key) if key else x.pop("_legacy%d" % 0, None))

    def conv(self, name):
        self.o.zint(CONVERSION_TYPES.index(name) if name is not None else -1)

    def bigint(self, b):
        self.o.zint(b["sign"] * len(b["words"]))
        for w in b["words"]: self.o.i32(w)

    def prim(self, t, x):
        o = self.o
        if t in OBJECT_ARRAYS:
            o.varint(len(x["items"]))
            for e in x["items"]: self.obj(e)
            return
        wr = {1: o.bool, 4: o.u8, 7: o.i16, 10: o.f64, 13: o.f32, 16: o.zint, 19: o.zlong, 22: o.i16, 25: o.utf}
        arr = {3: o.bool, 6: o.u8, 9: o.i16, 12: o.f64, 15: o.f32, 18: o.zint, 21: o.zlong, 24: o.i16}
        if t in wr:
            wr[t](x["value"])
        elif t in arr:
            o.varint(len(x["value"]))
            for e in x["value"]: arr[t](e)
        elif t == 40:
            self.bigint(x["value"])

    def enc(self, enc, val):
        o = self.o
        if enc == "object":
            return self.obj(val)
        if enc == "objectArray":
            o.varint(len(val))
            for e in val: self.obj(e)
            return
        if enc == "parcel":
            raw = bytes.fromhex(val["$parcel"]) if val else b""
            o.varint(len(raw)); o.b += raw; return
        if enc == "conversionType":
            return self.conv(val)
        if enc in ("pluginConfig", "pluginSettingConfig"):
            o.utf(val["package"]); o.utf(val["className"])
            raw = bytes.fromhex(val["bundle"]) if val["bundle"] else b""
            o.varint(len(raw)); o.b += raw
            o.utf(val["blurb"])
            o.varint(len(val["relevantKeys"]))
            for k in val["relevantKeys"]: o.utf(k)
            o.varint(len(val["outputs"]))
            for m in val["outputs"]:
                o.utf(m["name"]); o.utf(m["label"]); self.obj(m["variable"])
            o.bool(val["flag"])
            if enc == "pluginSettingConfig":
                o.zint(val["timeout"])
                if o.version >= 84: o.bool(val["flag2"])
            return
        if enc == "floatMatrix":
            o.varint(val["rows"]); o.varint(val["cols"])
            for f_ in val["values"]: o.f32(f_)
            return
        {"zint": o.zint, "zlong": o.zlong, "varint": o.varint, "string": o.utf, "string?": o.utf, "uri": o.utf,
         "i32": o.i32, "i64": o.i64, "i16": o.i16, "u16": o.u16, "bool": o.bool, "f32": o.f32, "f64": o.f64,
         "u8": o.u8, "i8": o.u8}[enc](val)


def main():
    args = sys.argv[1:]
    schema_path = os.path.join(HERE, "..", "schema", "flo-schema.json")
    if "--schema" in args:
        k = args.index("--schema"); schema_path = args[k + 1]; del args[k:k + 2]
    cmd, files = args[0], args[1:]
    s = Schema(schema_path)
    rc = 0
    for f in files:
        data = open(f, "rb").read()
        try:
            flow = Reader(s, data).read_file()
        except FloError as e:
            print("FAIL %s: %s" % (f, e)); rc = 1; continue
        if cmd == "dump":
            json.dump(flow, sys.stdout, indent=1); print()
        else:
            back = Writer(s, flow["version"]).write_file(json.loads(json.dumps(flow)))
            same = back == data
            if not same:
                k = next((j for j in range(min(len(back), len(data))) if back[j] != data[j]), min(len(back), len(data)))
                print("DIFF %s: round trip differs at byte %d (%d vs %d bytes)" % (f, k, len(back), len(data))); rc = 1
            else:
                print("OK   %s: v%d, %d top-level statements, %d bytes, round trip identical" % (f, flow["version"], len(flow["statements"]), len(data)))
    sys.exit(rc)


if __name__ == "__main__":
    main()
