# automate-data

Read and write flow files (`.flo`) of [Automate](https://llamalab.com/automate/) for Android, from Kotlin Multiplatform.

The `.flo` format is undocumented. This project describes it (from interoperability analysis of the app, version 1.54.0)
and provides a library that reads every format version and writes files byte-for-byte identical to the app's.

> Not affiliated with or endorsed by LlamaLab. No code or assets of the app are included.

## What's here

| Path | Contents |
|---|---|
| [`lib/`](lib/) | Kotlin Multiplatform library (JVM, JS, macOS, iOS, Linux) and a JVM CLI. See [lib/README.md](lib/README.md). |
| [`notes/FORMAT-draft.md`](notes/FORMAT-draft.md) | The file format: container, primitives, object stream, expression AST, block layouts, validation status. |
| [`schema/flo-schema.json`](schema/flo-schema.json) | Machine-readable layout of all 593 stream types: fields, encodings, version gates, migrations. |
| [`schema/overrides.json`](schema/overrides.json) | Hand-written layouts for the types that could not be extracted automatically. |
| [`tools/`](tools/) | Python tools: schema extraction, merge, Kotlin code generation, and a reference reader/writer (`flo.py`). |
| [`PLAN.md`](PLAN.md) | The plan this work followed. |

## Format in brief

```
u32  magic "LAFl" (0x4C41466C)
u16  format version (Automate 1.54.0 writes 115)
var  next block id (zigzag varlong)
var  block count, then that many objects
```

Objects are a tagged stream: a zigzag varint type id, then the type's fields (0 = null, negative = back-reference to
an earlier object). Blocks start with id, x, y; connections to the next block are object references, so the
flowchart graph is written depth-first. Expressions are stored as operator trees. Fields are gated on the file's version.
Details: [notes/FORMAT-draft.md](notes/FORMAT-draft.md).

## Quick start

```kotlin
val flow = Flo.read(File("My flow.flo").readBytes())
flow.statements.forEach { println("${it.type.name} #${it.id} -> ${it.connections()}") }
File("copy.flo").writeBytes(Flo.write(flow))   // identical bytes
```

```
cd lib && ./gradlew jvmTest
```

## Status

- Verified: 15 real flows, format versions 3–115, read and re-written byte-identical (Python reference and Kotlin).
- Most of the ~430 block types are covered by the extracted schema but not yet by sample files.
- Converting an old file to version 115 adds and drops fields but does not yet apply the app's value migrations.
- Plug-in blocks keep the plug-in's Android Bundle as opaque bytes.

## Regenerating the schema

The extraction tools run over a JADX decompilation of the Automate APK, which is not part of this repository.
Decompile your own copy of the app into `decompiled/`, then:

```
python3 -I tools/extract_schema.py decompiled/sources schema/types.json
python3 -I tools/build_schema.py schema/types.json schema/overrides.json schema/flo-schema.json
python3 -I tools/gen_kotlin.py schema/flo-schema.json lib/src/commonMain/kotlin/automateflow/schema/Catalog.kt
```
