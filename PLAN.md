# Plan: Reverse engineer Automate's flow export (.flo) and build a Kotlin read/write library

## What I found
- No Automate APK or `.flo` samples in the working folder yet; no adb device was attached at the start.
- REA is set up but has no JADX/Ghidra provider (per REA-setup.md), so DEX decompilation may be thin. Installing JADX (`brew install jadx`) and registering it with REA is likely needed.

## Phase 1: Get inputs
- Connect to the phone over wireless adb (`adb connect <phone>:5555`), then pull `com.llamalab.automate` with REA's `pull_adb_package` into `automate-flow/apk/`.
- Pull sample `.flo` exports from the same phone (`list_adb_directory` / `pull_adb_file`), and use it later to import flows the library writes.
- Collect sample exports: a few `.flo` files, from an empty flow up to one using many block types, variables, comments and subroutines.
- Make "diff pairs": export the same flow twice with one change (rename, move a block, change a field) to isolate each field's bytes.

## Phase 2: Static analysis with REA
- `inspect_android_package` for manifest, intent filters and MIME types tied to `.flo` import/export.
- Use `search_strings` / `search_android_classes` for "flo", "export", "import", GZIP/Deflater, DataOutputStream, Parcel, protobuf.
- Trace the export path with `trace_android_references` / `inspect_android_method` from the share/export action down to the serializer.
- Map the format: magic/header, version, compression, flow metadata, block list, block type IDs, per-block field encoding, connections, and any checksum or signature.
- Catalogue block types: the registry mapping type ID to block class, and each block's field schema (there are several hundred blocks, so extract this as generated data, not by hand).
- Record open questions with `record_unknown` and close them using the diff pairs.

## Phase 3: Validate the spec
- Write a throwaway Python parser (run with `-I`) to check the spec against every sample.
- Byte-exact round trip: parse then re-serialize each sample and compare.
- Optional runtime check: Frida hook on the serializer to dump structured values while exporting.

## Phase 4: Kotlin library
- Kotlin Multiplatform Gradle project in `automate-flow/lib` (decided), same style as kmp-jsoncanvas-obsidian; reads every format version, writes v115.
- Layers: low-level reader/writer (header, compression, primitives) → typed model (Flow, Block, Connection, Variable) → block-type registry with a generic fallback for unknown types so unknown data is preserved.
- API: `Flo.read(bytes): Flow`, `Flo.write(flow): ByteArray`, plus a builder DSL for new flows.
- Tests: round-trip every fixture byte-exact; golden tests for each decoded field; a flow written by the library imports cleanly into Automate on a device.

## Deliverables
- FORMAT.md spec with evidence links, the Kotlin library, fixtures, and a small CLI to dump a `.flo` as JSON.

## Caveats
- Decompile only for interoperability with your own exports; don't ship Automate code or assets in the library.
- If exports are encrypted or signed, scope may change (read-only, or depends on the key path found).
