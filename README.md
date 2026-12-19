# automate-data

Read and write flow files (`.flo`) of [Automate](https://llamalab.com/automate/) for Android, from Kotlin Multiplatform.

The `.flo` format is undocumented. This project describes it (from interoperability analysis of the app, version 1.54.0)
and provides a library that reads every format version and writes files byte-for-byte identical to the app's.

> Not affiliated with or endorsed by LlamaLab. No code or assets of the app are included.

Targets: JVM, JS (Node), macOS arm64, iOS arm64 / simulator, Linux x64.

## Usage

```kotlin
val flow = Flo.read(File("My flow.flo").readBytes())        // any format version up to 115
for (b in flow.statements) println("${b.type.name}#${b.id} at ${b.x},${b.y} -> ${b.connections()}")
File("copy.flo").writeBytes(Flo.write(flow))                 // byte-identical to the input

// Build a flow in code
val flow = Flow()
val begin = flow.add(Block.create("FlowBeginning"))
val toast = flow.add(Block.create("ToastShow", y = 4))
begin["onComplete"] = toast
toast["message"] = StringTemplate(mutableListOf("Hi ", ""), mutableListOf(FunctionCall.of("upperCase", Variable("name"))))
val bytes = Flo.write(flow)                                  // version 115
```

```
./gradlew jvmTest          # tests (sample round trips run when a samples/ folder is present)
./gradlew jvmJar           # library + CLI jar
```

### CLI (JVM)

```
flo dump FILE.flo      readable JSON
flo check FILE.flo...  parse + byte-exact round trip
flo demo OUT.flo       write a small flow built in code
```

## Model

- `Flow`: format version, next block id, and the blocks. Title and description are not part of the file.
- `Block`: any of the ~430 block types, described by `Catalog` (field names, encodings, version gates, roles).
  Connections hold the next `Block`, expressions hold `Expr` nodes, result variables hold `Variable`.
- Expressions: `NumberLiteral`, `StringLiteral`, `Variable`, `StringTemplate`, `BinaryExpr`, `UnaryExpr`,
  `ConditionalExpr`, `ArrayLiteral`, `DictionaryLiteral`, `Constant`, `FunctionCall`. `ExprFormat.format` prints Automate syntax.
- The model is a graph with identity semantics: reusing one instance in two places writes a back-reference, as the app does.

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
Details: [docs/FORMAT-draft.md](docs/FORMAT-draft.md).

## Layout

| Path | Contents |
|---|---|
| `src/` | Kotlin Multiplatform library and JVM CLI (`src/jvmMain`). |
| [`docs/FORMAT-draft.md`](docs/FORMAT-draft.md) | The file format: container, primitives, object stream, expression AST, block layouts, validation status. |
| [`docs/PLAN.md`](docs/PLAN.md) | The plan this work followed. |
| [`schema/flo-schema.json`](schema/flo-schema.json) | Machine-readable layout of all 593 stream types: fields, encodings, version gates, migrations. |
| [`schema/overrides.json`](schema/overrides.json) | Hand-written layouts for the types that could not be extracted automatically. |
| [`tools/`](tools/) | Python tools: schema extraction, merge, Kotlin code generation, and a reference reader/writer (`flo.py`). |

## Status and limits

- Verified: 15 real flows, format versions 3–115, read and re-written byte-identical (Python reference and Kotlin), and a flow built in code imports into Automate 1.54.0.
- Most of the ~430 block types are covered by the extracted schema but not yet by sample files.
- `Flo.write(flow, version)` with a different version only adds and drops fields; the app's value migrations of old
  fields (listed as `migrations` in the schema) are not ported yet.
- Plug-in blocks keep the plug-in's Android Bundle as opaque Parcel bytes.
- A few legacy fields keep obfuscated names from the app (e.g. `f16849L1`).

## Regenerating the schema

The extraction tools run over a JADX decompilation of the Automate APK, which is not part of this repository.
Decompile your own copy of the app into `decompiled/`, then:

```
python3 -I tools/extract_schema.py decompiled/sources schema/types.json
python3 -I tools/build_schema.py schema/types.json schema/overrides.json schema/flo-schema.json
python3 -I tools/gen_kotlin.py schema/flo-schema.json src/commonMain/kotlin/automateflow/schema/Catalog.kt
```
