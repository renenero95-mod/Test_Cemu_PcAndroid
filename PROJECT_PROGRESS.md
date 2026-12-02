# PROJECT_PROGRESS

Last update: 2026-12-01 · Sessions 10–12 (PE / plain-XEX2 sources in the pipeline; PE import layer; package quota) after Sessions 8–9 (native ARM64 backend, package/FCV integration, optional on-device JNI runtime) after Session 7 · APK verified on device by the owner (0.4.0 runs); ISA-2 PPC subset, XISO read-only inspection/extraction, UI fixes

## Session protocol
Same project, same ZIP, updated each session; update this file at the end of every session; minimal chat;
ZIP is extracted → GitHub → Actions builds the APK. Details: `AI_DEVELOPMENT_RULES.md` §12.
**Upload the *contents* of the extracted folder to the GitHub repo root** (`.github/` must be at the root).

## Understanding (short)
One APK containing: Library, Conversion Engine, Smart Conversion Cache, Final Conversion Validator,
Converted Games (separate library), Game Runtime, Diagnostics, Settings. Conversion and launch are inside the
same app. Strict honesty: status comes from independent validation, never from a conversion percentage.

## Completed
- **Session 12 (0.21.0-quota):** converted-package storage quota with LRU eviction: `PackageStore.markUsed/lastUsed/sizeOf/enforceQuota` (use marker `last-used` outside the hash-bound files; ties: larger first, then id; protected `keep` set; stops when only kept packages remain). App: 2 GiB quota enforced after each job (the package just produced is never evicted), use time recorded on run/reuse, Settings shows quota. 364 tests (3 new). The library's sources are never evicted (packages are a rebuildable cache). Not done: user-configurable quota, per-game "pin", eviction of job work files.
- **Session 11 (0.20.0-pe-imports):** import layer for PE images: standard PE import directory (by name/ordinal) bound to stubs (`li r0,N; sc; blr` at 0x7F000000, IAT patched), only the project's `c2a_host` services (print_int, exit) resolve; unresolved imports are named (`PE-IMPORTS` event, manifest `imports*`, FCV `imports` WARN) and stop execution with their host-call number; malformed directories refused. Memory-map blob `C2AIMG2` carries the import list (hash-bound). Found and fixed while testing: IAT must be patched big-endian (guest byte order) even for little-endian-header PEs. 361 tests (8 new). **Not done:** Xbox 360 kernel/library exports, XEX2 import-library tables (layout not found), relocations, real images.
- **Session 10 (0.19.0-pe):** PE32 PowerPC files and XEX2 files with a plain (not encrypted, not compressed) payload now go through the whole pipeline (validate → load → extract → translate → ARM64 (32-bit addressing) → package → FCV). New `GuestImage` (FX1/PE) replaces `Fx1Image` in `PackageRuntime.Loaded`; `SourceKind.PE`; `SourceImages`; package `c2a-cgp/3` (`imageKind`, `addr32`, `image-pe.bin` hash-bound); only the executable section holding the entry is translated, calls into other sections are external targets run by the interpreter fallback. 353 tests (13 new, synthetic images only); mutation "PE codegen with wrong address mode" caught by `native-reproducible`.
  **Not done:** import/kernel layer (calls into other modules stop execution, `PE-NO-IMPORTS` logged), relocations, real console images unverified, no hardware run. Encrypted/compressed XEX still refused (no decryption/decompression, never to be added). Details: `docs/PE_PIPELINE.md`.
- **Session 9 (0.18.0-native-jni):** on-device native path, optional: C++ runtime (`app/src/main/cpp`: guest-memory model equal to `GuestMemory`, helper table, mmap RW→RX `CodeBuffer`), JNI glue, `NativeBridge`/`JniNativeBackend` (same verified Kotlin dispatcher), Gradle `-Pc2a.native=true`, CI jobs `native-host-test` and `build-apk-native` (non-blocking), button "Run ARM64 (device)" (result compared with the reference interpreter). Codegen `c2a-a64/2` (helpers follow the C calling convention). Host test with ASan/UBSan passes; layout/fault-code consistency C++↔Kotlin is checked by preflight.
  **Bug found and fixed:** `GuestMemory.find` signed overflow near 2^63 (wrong region / exception) — Kotlin + C++, regression tests (340 tests). **Not built with the NDK, not run on a device.**
- **Session 8 (0.17.0-arm64) — realignment with the product goal (one APK: convert to native ARM64 + validate + run from the app):** new `arm64` package: AArch64 encoder (131 forms equal to `llvm-mc`), assembler with labels, **IR → AArch64 code generator** (`c2a-a64/1`, integer/CR/carry/shift/rotate/divide/branch/memory-helper steps; floating point, FPSCR and `sc` stay in the counted interpreter fallback and are listed in the coverage report), AArch64 simulator for offline execution, dispatcher `NativeExecutor` with exact STEP_LIMIT/fault/partial-effect equivalence, `NativeProgramIo` index with strict parsing.
  Package `c2a-cgp/2`: `native-arm64.bin` + `.index` hash-bound in the manifest; cache key includes the generator version; Final Conversion Validator gains `native-loadable`, `native-reproducible`, `native-differential` (generated code vs reference interpreter; mismatch = FAIL). App: "Run ARM64 (sim)" on Converted games (default Run still uses the IR runtime).
  Evidence: all DifferentialTest programs (incl. 900 random + 900 random 32-bit-EA) now also run through generated code and match the interpreter; `llvm-mc` decodes all 383,760 generated words of 900 random programs; mutation check 13/16 killed (3 survivors: 2 equivalent, 1 dead code removed). 337 tests. **Not executed on ARM64 hardware; no on-device native backend yet** (see `docs/NATIVE_BACKEND.md`).
- **Session 7j:** opt-in 32-bit effective-address mode (`GuestMemory.addr32`: only the low 32 bits of an EA are used for storage access/fetch, registers stay 64-bit; indirect branch targets truncated via `GuestMemory.targetOf`), used by `PeLoader` images; FX1 keeps 64-bit addresses.
  Basis: a secondary source (Xenia CPU architecture page) says the CPU runs "64-bit in 32-bit mode"; unconfirmed on real hardware. Reservation addresses compared untruncated. Differential tests (500 random programs + targeted) in both modes; 6 mutations, 6 caught (2 after extra assertions). 310 tests. App version 0.16.0-addr32.
  Research note: public pages found did not give the raw XEX2 import-library layout (0x103FF), so no import-library parser was written from memory.
- **Session 7i:** static PE loader (`pe/PeLoader`): maps sections of a plain (unencrypted, uncompressed) PE32 PowerPC image into guest regions at the preferred base (permissions from section flags, zero-fill, W^X refused, overlap/4 GiB/size caps, entry must be aligned and inside code), stack region, fresh memory per run;
  refuses anything inconsistent with a reason; no relocations, no imports, no decryption. "XEX details" now also prints the mapping verdict. Tested on synthetic PE only (run end-to-end in the interpreter). 304 tests; 8+1 mutations all caught. App version 0.15.0-pe-loader.
  (The 64-bit EA question noted here is addressed in 7j.)
- **Session 7h:** ISA-8: `mtspr XER` (CA only) + minimal FPSCR (mffs/mtfsf/mtfsfi/mtfsb0/1, Rc=1 -> CR1; unmodelled modes fault explicitly with `UNSUPPORTED_FP_MODE`); IR `c2air/8` (`mffs`, `mtfsf`, `mtfsfi`, `mtfsb`, `mtspr 1`);
  hand-computed + all 256 masks x values x initial FPSCR + all fields/bits + random differential tests; 12 mutations, 12 caught. 292 tests. App version 0.14.0-isa8.
- **Session 7g:** ISA-7 PPC subset: CR bit logic, mcrf/mfcr/mtcrf, mfspr XER (CA only), sync/cache hints as no-ops, byte-reversed loads/stores, lwarx/ldarx/stwcx./stdcx. (single-processor reservation);
  IR `c2air/7` (`crop`, `mcrf`, `mfcr`, `mtcrf`, `hint`, `ldr`, `str`, `lar`, `scx`); hand-computed + all-mask/all-bit + offset matrices + random differential tests; 14 mutations, 13 caught + 1 closed by a new test (ra=0 literal). 279 tests. App version 0.13.0-isa7.
- **Session 7f:** floating-point subset (ISA 6): FPR state, loads/stores (single/double, update, indexed), arithmetic incl. fused multiply-add, fsel, conversions, fcmp; host-independent NaN rules; FPSCR not modelled;
  IR `c2air/6`; hand-computed tests + ~25k-combination edge matrix + random programs (interpreter `FpRef` vs executor `FpIr`, written independently); 10 mutations, 8 caught + 1 equivalent + 1 closed by a new test. 253 tests. App version 0.12.0-fp.
- **Session 7e:** static payload report for unencrypted/uncompressed XEX2: PE32 header parser (both byte orders), per-section PowerPC coverage against the modelled subset, shown under "XEX details";
  encrypted/compressed payloads are never read. 237 tests (synthetic PE/XEX only). App version 0.11.0-payload-report.
- **Session 7d:** ISA-5 PPC subset: 64-bit rotates (rldic*/rldc*), sld/srd/srad/sradi, cntlzd, divd/divdu, mulhd/mulhdu, lmw/stmw; IR `c2air/5` (`rot64`, `sh64`, `div64`);
  hand-computed + exhaustive (sh x mb, amounts 0..130) + edge-matrix + random differential tests; 10 mutations injected, 8 caught, 2 equivalent. 230 tests. App version 0.10.0-isa5.
- **Session 7c:** ISA-4 PPC subset: nor/nand/andc/orc/eqv, extsw, rlwnm/rlwimi, mulhw/mulhwu, 64-bit compares, ld/ldu/lwa/std/stdu + indexed forms (8-byte guest memory access),
  IR `c2air/4`; hand-computed + edge-matrix + random differential tests; 8/8 injected mutations caught. 215 tests. App version 0.9.0-isa4.
- **Session 7b:** ISA-3 PPC subset: update-form loads/stores, divw/divwu (explicit ARITHMETIC fault), XER[CA] family (addic/addic./subfic/addc/adde/addze/subfc/subfe/srawi/sraw)
  through decoder, interpreter, IR (`c2air/3`), executor (independent BigInteger carry), translator, assembler, hand-computed + edge-matrix + random differential tests;
  8 mutations injected, 7 caught (1 equivalent). 202 tests. App version 0.8.0-isa3.
- **Session 7:** `ByteSource` abstraction + direct "Open disc image (no copy)..." (SAF file descriptor, positional reads; no 7.8 GB duplicate), import progress text,
  XEX details extended (title ID / media ID / module name, experimental). 185 tests. App version 0.7.0-direct-disc. Not tested on real files.
- **Session 6:** `XexFormatInfo` (encryption/compression/entry/base, info only) + "XEX details" button; pipeline rejection message now states the payload class;
  storage accounting + "Clear converted packages"/"Clear finished-job files" (Settings), jobs with removed source flagged and not runnable; library size line. 179 tests.
- **Session 5:** Owner installed the 0.4.0 APK from CI: it runs; a 7.8 GB `.iso` was imported and statically analysed (reported UNKNOWN: no XEX magic).
  Added: ISA-2 PPC subset (mulli/mullw/mulld, xor, logical immediates, neg/ext/cntlzw, slw/srw, rlwinm, byte/half loads+stores, indexed forms, bcctr) through
  decoder, interpreter, IR (IR format c2air/2, cache keys change), executor, validator, tests (edge-value matrix + random differential, mutation-checked);
  `Fx1Samples.checksum()` (second sample, expected value computed independently in Kotlin); mode picker (STRICT/BALANCED/EXPERIMENTAL) in Library;
  `core/xiso` read-only XDVDFS reader + "Inspect disc"/"Extract" (plain byte copy) in the Library tab (`docs/XISO.md`); bottom-nav label no longer wraps.
  Real-world check pending: XISO reader has only been tested on synthetic images.
- **Session 4 (Phase 3 PoC):** `:core/ppc` (PowerPC subset decoder + reference interpreter + assembler), `:core/fx1` (synthetic container, sample),
  `:core/ir` (C2A-IR, AOT translator, executor with explicit counted interpreter fallback, canonical text), `:core/convert` (content-addressed
  `PackageStore`, cache key, `PackageRuntime`, `PackageValidator` = FCV with reproducibility + differential smoke test, resumable checkpointed
  `JobRunner` + 6 stages). App: "Add sample", Run/Pause/Resume/Cancel/Report for jobs, Converted games list with Run. Docs: `docs/FX1_PIPELINE.md`.
  Bug found by tests and fixed: translator treated the word after an unconditional `blr` as reachable.
  XEX sources are rejected by the pipeline with `FORMAT-UNSUPPORTED` (explicit; not converted).
- **Session 3 (Phase 2 slice):** `SourceLibrary` (content-addressed immutable storage, streaming SHA-256, atomic, cancel/space/IO safe,
  verify/remove), `JobFactory` + `JobStore` (persistent jobs with reference metadata). App: "Add file…", library list with
  Create job / Verify / Remove, Jobs list with Cancel / Remove. Docs: `docs/LIBRARY_AND_JOBS.md`.
- **Session 3:** `:core/xex` — identifier-file parser (`XexIdentifierParser`), report-safe summaries (length + fingerprint),
  `XexHeaderProbe` (experimental, bounds-checked XEX2 base header; XEX1 magic only), `SourceAnalyzer` (streaming SHA-256 +
  size + header probe), `XexReferenceCheck` (compare with source SHA-256 → FCV checks + events). Integrated in
  `ConversionJob.reference` and `DiagnosticReport.xexReference` (TXT/JSON). App: Library import of `.txt`, private store,
  "Analyze file…" (read-only), Diagnostics shows reference + probe events. Docs: `docs/XEX_IDENTIFIERS.md`.
- **Session 3:** Gradle wrapper (8.9) + `.gitattributes`; CI `sdkmanager` step made robust; preflight checks wrapper/CI version match.
- Clarified XEX workflow: static inspection/parsing/hashing/disassembly is allowed and does not execute XEX.
- Removed blanket assumption that all XEX reading requires decryption; encrypted sections are reported opaque.
- Clarified `.xex` preflight exclusion as repository hygiene only, not a ban on external user-selected inputs or parser development.
- Read all spec files + owner instructions (photos).
- **Phase 0 (first pass):** `docs/PHASE0_DEPENDENCY_AUDIT.md`, `docs/dependencies.json`,
  `docs/PHASE0_POC_PROPOSAL.md` (synthetic C2A-FX1 fixture slice). Nothing approved.
- **`:core` (pure JVM Kotlin, no Android dep):**
  - Job state machine (QUEUED→…→READY, PAUSED/NEEDS_USER_ACTION resume to same stage, terminal states),
    checkpoints (reuse only if verified + same input hash + same tool version; verified never overwritten by failed),
    typed `StageResult`, `complete(fcv)` refuses READY when FCV = FAIL.
  - Diagnostics: severity/domain/route enums, `BoundedEventLog` (dedup+count, bounded, severity eviction, dropped counter).
  - Validation: FCV aggregation (no evidence ⇒ FAIL), `StatusPolicy` (no percentage / no user annotation as input;
    EXPERIMENTAL mode never Stable).
  - Report: TXT + JSON writers; "not measured" for unmeasured counts; user annotation separate and labelled.
- **`:app` (Kotlin/Compose shell):** 5 sections (Library, Jobs, Converted, Diagnostics, Settings), honest
  "not implemented" states, environment report with manual TXT/JSON share and list of exported metadata.
- **CI** `.github/workflows/android-ci.yml`: preflight → core tests → (lint, non-blocking) → debug APK + validation + BUILD_INFO.
- Tools: `tools/preflight.py`, `tools/update_manifest.py`; `PACKAGE_MANIFEST.json` regenerated.

## Remaining
**Phase 1 (finish):** confirm first green CI run; make lint blocking;
pin GitHub Actions to commit SHAs; app instrumented/UI smoke test; app-side persistence skeleton (job/report store).
**Phase 0 (finish):** read real LICENSE files; choose backend family (AOT-C++ + toolchain vs own IR→ARM64 vs interpreter-first)
via a device spike. XEX static metadata/parser work can proceed independently.
**Phase 2 (finish):** storage quota/eviction, flag jobs whose source was removed, mode picker in UI, format detection beyond XEX magic
(fixture first), XEX section table parsing (static, opaque if encrypted), instrumented test of SAF import.
**Boundaries (stated, not decided by this project):** a retail game's `default.xex` normally has an encrypted and/or compressed payload. Decrypting or
unlocking it would circumvent a protection and is NOT implemented and will not be added here. Real-game conversion is therefore only possible for inputs whose
payload is usable as provided; for others the app stops with an explicit "not supported" result. Owner decision D4 (what XEX1/XEX2 codes mean) is still open.

**Next (Session 10 candidates):** read the first CI result of `build-apk-native` and the device result of "Run ARM64 (device)", then native multi-segment dispatch loop + direct-buffer guest memory; wire `PeLoader` into the pipeline as an input kind (+ PE import names); native lowering of floating point; block chaining.
**Other candidates:** per-section/page-descriptor view of XEX2 (static, opaque if encrypted); import-table parse (names only) of plain PE; wiring `PeLoader` into the pipeline as an input kind.

**Phase 3 (finish):** real XEX loading (section table, imports, kernel/system API layer) — large, unresearched; wider PPC coverage (remaining: FPSCR status tracking by FP arithmetic/mcrfs, fres/frsqrte, full XER (SO/OV), dcbz, string ops (lswi/stswi), mftb, VMX/VMX128; FP/VMX); ~~native ARM64 emission (D2)~~ done offline in Session 8 (own IR→ARM64 AOT + interpreter fallback; JIT/hardware path pending); graphics/audio/input host; performance measurements on a device;
recovery stage (`RECOVERING`) beyond the runtime interpreter fallback; storage quota/eviction for packages and work dirs.
**Later phases:** cache (key = source hash + tool versions + options), FCV with real checks, runtime host
(video/audio/input), recovery routes, performance work, release signing.

## Blockers and decisions
- **D4 (owner to confirm):** meaning of XEX1/XEX2 codes is unspecified; implemented as opaque identifiers (never keys).
  Only SHA-256-shaped values are comparable with the source hash; others are reported NOT_COMPARABLE.
- **D2 (technical, needs spike):** "convert on device" requires a code-generation path on Android; recompilers
  found emit C++ needing a compiler. Backend choice drives size/time/feasibility (see audit §2).
- **D3:** Whole-title compatibility is per-game research; keep the claim to what validated tests show.

## Verification status
| Item | Status |
|---|---|
| `:core` compile + 340 JUnit tests (253 earlier; Session 8 adds ARM64 encoder/simulator/codegen/package tests) (incl. differential interpreter-vs-IR, ISA-2 matrix, XISO, pipeline/resume/cache/cancel/FCV-fail; 1 root-skipped) | **RUN, PASS** (Kotlin 2.0.21 + JUnit 4.13.2, locally, outside Gradle); mutation spot-checks of runner/validator caught |
| `:app` Kotlin code vs. API stubs (syntax/types of own code) | **RUN, PASS**; real Compose/AndroidX API not checked |
| JSON output parses | **RUN, PASS** (Python `json`) |
| `tools/preflight.py` | **RUN, PASS** (final count in CHECK.md) |
| Workflow YAML parse (PyYAML) | **RUN, PASS** (syntax only) |
| Generated ARM64 code on real hardware | **NOT RUN** (JVM simulator only) |
| C++ runtime (`app/src/main/cpp`) on host x86-64 with ASan/UBSan | **RUN, PASS** (`tools/native_host_test.cpp`) |
| NDK/CMake build of `libc2a_native.so`, JNI calls, mmap RX on Android | **NOT RUN** (first CI run of `build-apk-native` / device) |
| Gradle build of `:core`/`:app` | **NOT RUN** (no network for plugins in sandbox) |
| Compose `:app` compile, APK | **NOT RUN** — first CI run is the verification |
| Dependency versions (AGP 8.7.3, Gradle 8.9, Kotlin 2.0.21, Compose BOM 2024.12.01, …) | **UNVERIFIED** against registries |
| Workflow YAML semantics, SDK package names | **UNVERIFIED** (syntax only) |
| Licenses (XenonRecomp, ReXGlue) | **UNVERIFIED** |

## If CI fails (first run)
Send the failing job log. Likely suspects: AGP/Gradle/Kotlin/Compose version mismatch, SDK package names, Compose API drift.
