# automate-flow

Kotlin Multiplatform library to read and write Automate (`com.llamalab.automate`) flow files (`.flo`).
Targets: JVM, JS (Node), macOS arm64, iOS arm64 / simulator, Linux x64.

```kotlin
val flow = Flo.read(File("My flow.flo").readBytes())       // any format version up to 115
for (b in flow.statements) println("${b.type.name}#${b.id} at ${b.x},${b.y} -> ${b.connections()}")
File("copy.flo").writeBytes(Flo.write(flow))                // byte-identical to the input

// Build a flow in code
val flow = Flow()
val begin = flow.add(Block.create("FlowBeginning"))
val toast = flow.add(Block.create("ToastShow", y = 4))
begin["onComplete"] = toast
toast["message"] = StringTemplate(mutableListOf("Hi ", ""), mutableListOf(FunctionCall.of("upperCase", Variable("name"))))
val bytes = Flo.write(flow)                                 // version 115
```

## Model

- `Flow`: format version, next block id, and the blocks. Title and description are not part of the file.
- `Block`: any of the ~430 block types, described by `Catalog` (field names, encodings, version gates, roles).
  Fields: connections hold the next `Block`, expressions hold `Expr` nodes, result variables hold `Variable`.
- Expressions: `NumberLiteral`, `StringLiteral`, `Variable`, `StringTemplate`, `BinaryExpr`, `UnaryExpr`,
  `ConditionalExpr`, `ArrayLiteral`, `DictionaryLiteral`, `Constant`, `FunctionCall`. `ExprFormat.format` prints Automate syntax.
- The model is a graph with identity semantics: reusing one instance in two places writes a back-reference, as the app does.

## CLI (JVM)

```
flo dump FILE.flo      readable JSON
flo check FILE.flo...  parse + byte-exact round trip
flo demo OUT.flo       write a small flow built in code
```

## Limits

- `Flo.write(flow, version)` with a different version only adds/drops fields; the app's semantic migrations of
  old fields (listed as `migrations` in `../schema/flo-schema.json`) are not ported yet.
- Plug-in blocks keep the plug-in's Android Bundle as opaque Parcel bytes.
- Field names of a few legacy fields are obfuscated names from the decompiled app (e.g. `f16849L1`).

## Regenerating the catalog

`schema/flo-schema.json` is produced from the decompiled app; `src/commonMain/kotlin/automateflow/schema/Catalog.kt` is generated from it:

```
python3 -I tools/extract_schema.py decompiled/sources schema/types.json
python3 -I tools/build_schema.py schema/types.json schema/overrides.json schema/flo-schema.json
python3 -I tools/gen_kotlin.py schema/flo-schema.json lib/src/commonMain/kotlin/automateflow/schema/Catalog.kt
```
