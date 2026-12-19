# Automate .flo format — working notes (Automate 1.54.0-play, versionCode 267)

Evidence: decompiled with JADX 1.5.7 into decompiled/ (classes named below are JADX names).

## Container
- Big-endian. No compression, no signature/checksum (D0.S / D0.e).
- u32 magic 0x4C41466C ("LAFl")
- u16 version (writer: 115; importer rejects > 115). Version stored on the stream; fields are gated on it.
- if version >= 35: strings use varint length ("long UTF"), else u16 length (DataOutput.writeUTF). Modified UTF-8 (Java).
- zigzag varlong nextStatementId
- varint statementCount
- statementCount × object (each must be a statement, type 1000..1430); ids unique.
- Flow title/description are NOT in the file (title comes from the file name / share subject).

## Primitives (p020c4.e / p020c4.f)
- varint (d/f): unsigned LEB128, up to 5 bytes.
- zigzag int (a/c), zigzag long (b/d).
- readInt/readLong/readShort/Float/Double: big-endian fixed width.

## Object stream (Q3.c reader / Q3.d writer)
- tag = zigzag varint. 0 = null. < 0 = back-reference to object #(-tag) (1-based, in order of first appearance).
- > 0 = type id from registry Q3.g$d (binary search). Object is registered BEFORE its body is read for Q3.e types and object arrays, after the body for boxed primitives/primitive arrays (equivalent since those have no children).
- Writer dedups by identity (IdentityHashMap) — boxed Integers from the JVM cache can become back-refs.
- Statement graph is written depth-first: a connected statement (onComplete, onPositive...) is written inline where first referenced, later as back-ref.

## Type ids (Q3.g$d)
- 1..41: primitives, boxed and arrays; 25 String, 26 String[], 27 Object[], 28 I3.a (array value), 29 I3.e (dictionary value), 38/39 m3.b/m3.d (matrix?), 40/41 I3.b.
- 100..147: expression AST nodes (K3.*) and literals: 100 K3.d / 101 K3.s / 104 K3.J (number literal: f64), 102 I3.l (variable: UTF name), 105 K3.V (string template), 106 K3.W (string literal), 103/143/144/145/146 singletons (no body).
- 300..~450: expression functions (com.llamalab.automate.expr.func.*), args array via K3.a0 (version gate 47).
- 1000..1430: statements (blocks) com.llamalab.automate.stmt.*.

## Statement base (stmt.AbstractStatement)
- zigzag varlong id, zigzag int x, zigzag int y
- Action: + object onComplete
- IntermittentAction / IntermittentDecision: + object continuity (Integer)
- Decision: + object onPositive, object onNegative, + subclass hook q/u
- Then subclass fields; 167 classes gate fields on version (`N <= version`).

## Schema extraction (tools/extract_schema.py → schema/types.json)
- 577 registered object types; 527 extracted automatically from w0() readers (fields, encodings, min/max version), 50 need hand-written codecs (see docs/extract.log, git-ignored).
- Reader helpers that are inlined: Decision.q (virtual hook), Decision.p(c, v) (onNegative from v), IntermittentDecision.y(c, v) (continuity from v), Action.o (onComplete from 26), IntentAction.r(c, v) (intent fields, flags from v).
- Hand-written: 105 string template, 107/108/109 I3.b blobs, 132/133 list/dict literals, variadic functions (K3.a0 version gate 47), 28 array, 29 dictionary, Goto labels, plug-in blocks (plugin.w0), MotionGesture matrix, parcel-backed blocks (ShortcutStart Intent, C1552e0), legacy fix-ups (cameraId, notificationChannelId, ...).
- Flow provider over adb: denied (needs com.llamalab.automate.permission.ACCESS_CONTENT_PROVIDER), so samples must be exported from the app.

## Expression AST (ids 100..203)
- 100 BinLiteral / 101 HexLiteral / 104 NumberLiteral: f64 (display radix differs only)
- 102 Variable: string name. 106 StringLiteral: string.
- 105 StringTemplate (K3.V): varint n; n × string parts; (n-1) × object exprs; ((n-1)/8+1) bytes flag bits per expr.
- 107 BigInt (dec) / 108 BigInt (bin) / 109 BigInt (hex): zigzag int k (0 = zero, sign = sign of k), |k| × i32 BE magnitude words.
- Binary (2 objects): 110 +, 111 &&, 112 &, 114 <<, 115 >>, 116 >>>, 117 |, 118 ^, 119 ++ (concat), 121 /, 122 =, 123 >=, 124 >, 127 <=, 128 <, 129 %, 130 *, 135 !=, 136 ||, 137 subscript a[b], 138 -, 141 // (int div)
- Unary (1 object): 113 ~, 125 (…) group, 126 # (length), 131 neg -, 134 !, 139 unary +, 140 ++ (?)
- 120 ternary ?: (3 objects)
- 132 ArrayLiteral [..]: varint n; n objects (n=0 → empty)
- 133 DictLiteral {k: v as Type}: varint n; n × (key obj, value obj, ConversionType)
- ConversionType = zigzag int ordinal, -1 = none. Ordinals: Boolean, BooleanArray, Byte, ByteArray, Char, CharArray, Double, DoubleArray, Float, FloatArray, Int, IntArray, IntList, Long, LongArray, Short, ShortArray, String, StringArray, StringList, CharSequence, CharSequenceArray, CharSequenceList, Bundle, BundleArray, BundleList, Uri, UriArray, UriList, ComponentName, ComponentNameArray, ComponentNameList, Intent, IntentArray, IntentList, Rect, Uuid
- Constants (no body): 103 null, 200 Infinity, 201 NaN, 202 Now, 203 Pi
- 300..~450 functions: fixed arity → that many objects (U = 3 args, etc.); VariadicFunction (Max, Min, Concat, Extend, Union, Coalesce...): v>=47 varint n + n objects, else exactly 2 objects.
- Values: 28 Array: varint n + n objects. 29 Dictionary: varint n + n × (string key, object, ConversionType).

## Blocks needing hand codecs (layout only; semantics noted)
- S.b(c) icon-uri helper: 1 object, migrated via S.a when v < 99.
- Plug-in (1104/1105/1106 `plugin`, stmt.F0 / L0): string? package, string? class, Parcel(Bundle) as varint length + raw bytes (opaque), string? blurb, varint n + n string?, varint m + m × M0, bool; L0 adds zigint + (v>=84) bool.
- Goto: varint n + n Label objects + labelValue object.
- VariablesGive.taker: object (VariablesTake). VariablesTake/Subroutine: object arrays via cVar.g → varint n + n objects.
- MotionGesture: v>=46 object (m3.e gesture) else inline m3.d matrix (varint rows, varint cols, rows*cols f32); then string? name.
- NotificationShow, NotificationPosted, Interact, ServiceStart, DictionaryPut, AppUsage, FeatureUsage, DisplayPowerModeSet, ShortcutDecision: version-dependent layouts with semantic migrations; see docs/manual-readers.txt (private, git-ignored).
- 1200/1216/1217/1223/1274/1275/1360/1419 are runtime task objects (extend automate.S), not blocks; not expected in exports.

## Validation (2026-12-19)
- schema/flo-schema.json = extraction (tools/extract_schema.py) + schema/overrides.json, merged by tools/build_schema.py: 593 types, 0 incomplete.
- tools/flo.py check: 14 files (3 exports + 11 flows from the backup's automate.db `flows.data`), versions 3..110, all parse to EOF and re-serialize byte-identical.
- Backup .bak = ZIP (META-INF/MANIFEST.MF, automate.db SQLite, logs/). flows.data holds each flow in its original version (not upgraded).
- Not yet covered by samples: version 115 files, most block types.

## Kotlin library (repository root, 2026-12-19)
- KMP: jvm, js(node), macosArm64, iosArm64, iosSimulatorArm64, linuxX64. JVM tests 9/9 and JS tests 7/7 pass; native targets compile but native tests need full Xcode (only CommandLineTools installed, xcrun exit 72).
- All 15 samples round-trip byte-exact through the Kotlin codec (jvmTest SamplesTest).
- Extractor fixes found by the catalog test: nested-class w0 picked instead of the outer class (VariablesTake, DeviceKeepAwake, BluetoothScoSetState); `else` of `if (N > version)` now means v >= N.
- JADX code-duplication artifact in NotificationPosted.w0 fixed in overrides (dropMaxVersion 103).
- Device check: a flow built in code by the library (`flo demo`) imported successfully into Automate 1.54.0 on the phone (2026-12-19).
