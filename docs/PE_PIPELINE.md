# PE / plain-XEX2 sources in the conversion pipeline (Sessions 10–11, 0.19.0-pe / 0.20.0-pe-imports)

## What is implemented
Sources that can now go through the whole pipeline (validate → load → extract → translate → ARM64 → package → Final Conversion Validator):

| Source | Condition | Result |
|---|---|---|
| C2A-FX1 fixture | as before | unchanged (package kind `fx1`) |
| PE32 file (`SourceKind.PE`, MZ + PE headers in the first 64 KiB) | PowerPC big-endian machine (0x1F1/0x1F2/0x1F3), sections plain in the file, passes `PeLoader` policy | package kind `pe` |
| XEX2 | file-format-info header says *not encrypted, not compressed*; payload at the header's data offset loads as a memory-layout PE | package kind `pe` |
| XEX2 encrypted / compressed / unknown payload, XEX1 | — | `FORMAT-UNSUPPORTED`, nothing packaged. **No decryption or decompression exists and none will be added.** |

## How
* `convert/GuestImage.kt`: `GuestImage` = memory map + entry + stack + address mode + the contiguous *translated code range*. `fromFx1`, `fromPe`, `fromBlob`. `ImageBlob` = strict serialized memory map (`C2AIMG1\0`, big-endian, no trailing bytes, no overlap, ≤ 64 MiB).
* `convert/SourceImages.kt`: source → image (FX1 parse / `PeLoader` / XEX2 plain payload). Refusals carry the loader's reason.
* Stages are kind-agnostic: the chained hash is `GuestImage.identity` (FX1 keeps its previous formula). `extract.properties` carries `kind`, and for PE `imageSha256`, `codeBase`, `codeSize`, `identity`; `loadExtracted` re-verifies all of them on resume.
* Package `c2a-cgp/3`: manifest keys `imageKind` (`fx1`/`pe`), `addr32`, and for PE `imageSha256` bound to `image-pe.bin`. Packages without `imageKind` are FX1 (older packages stay valid). Unknown kind = integrity problem.
* PE packages are translated from the executable section that contains the entry point, with **32-bit effective addressing** (`A64CodeGen(addr32 = true)`, `GuestMemory(addr32 = true)`). The FCV regenerates the ARM64 code with the *image's* address mode, so a package built in the wrong mode fails `native-reproducible` (mutation-checked).
* Other executable sections are not translated: calls into them are external targets (reported by `TRANSLATED`, `unresolved-operations`; STRICT mode refuses, BALANCED accepts) and run through the counted interpreter fallback. Tested: the IR runtime and the generated code agree with the reference interpreter (`ir.fallbackSteps > 0`).
* UI: "Create job" is enabled for FX1, PE and XEX2 sources (an XEX2 that cannot be converted ends as FAILED with the exact reason).

## Import layer (Session 11)
* `pe/PeImports.kt` binds the **standard PE import directory** (20-byte descriptors, 32-bit thunks, by name or by ordinal `#N`) found in the mapped sections: every IAT slot is overwritten (big-endian, as the guest reads it) with the address of a 16-byte stub in a read-only executable region at `0x7F000000` (`li r0,N ; sc ; blr`). Malformed directories, unprintable names, duplicate slots or >4096 imports are **refused**, not repaired.
* Implemented providers: only the project's own module `c2a_host` (`print_int`, `exit`, = the existing host calls 1 and 2). Everything else is an *unresolved import*: its stub raises host call `0x1000+index`, the run stops with UNSUPPORTED naming that number; never a made-up return value.
* Reporting: analyze event `PE-IMPORTS` (names of unresolved imports), manifest `importsTotal/importsResolved/importsUnresolved` (`id:module!name`), FCV check `imports` (WARN while any import is unresolved; non-mandatory, the package is still an honest, validated conversion). The import list is part of the hash-bound memory map (`C2AIMG2`).
* Stub calls execute through the counted interpreter fallback in the IR runtime and in the generated-code runtime; reference/IR/ARM64-sim agree (tested, including the stop at an unresolved import).
* This is **not** a Windows/Xbox import model: it only demonstrates the mechanism and makes unresolved dependencies explicit. Xbox 360 kernel exports are not implemented.

## What is NOT implemented / not verified
* **No Xbox 360 kernel/library layer.** `PE-NO-KERNEL` is logged on every PE job. The XEX2 import-library layout (0x103FF) was not found in public sources and is not parsed from memory.
* No relocations (preferred base only), no TLS, no exports/resources, no multi-module games.
* Real console images are unverified: header byte order is auto-detected and the XEX payload is *assumed* to be a memory-layout PE image. All tests use synthetic images.
* Only the section containing the entry point is translated.
* The meaning of the XEX1/XEX2 identifiers in the project text (D4) is still open; they remain reference metadata compared by `XexReferenceCheck`, never keys.
* Generated ARM64 still ran only in the JVM simulator, never on hardware.
