# Native ARM64 backend (Sessions 8–9)

Goal (owner, unchanged): one APK that converts as much guest code as technically possible ahead of time into native ARM64, keeps
the verified result in the Smart Conversion Cache, validates it independently, and runs it from inside the app; what cannot be
converted is handled by the runtime fallback (interpreter), never silently.

## Where it sits

```
PPC words ──PpcTranslator──▶ C2A-IR ──A64CodeGen──▶ AArch64 segments (native-arm64.bin + native-arm64.index)
                               │                                   │
                       IrExecutor (reference IR)          NativeExecutor (dispatcher)
                               │                                   ├─ segment at pc and step budget covers it → generated code
                       PpcInterpreter (oracle)  ◀──────────────────┴─ otherwise exactly one instruction in the interpreter (counted)
```

* `arm64/A64.kt` – encoder for the subset the generator emits (131 forms, every one compared with `llvm-mc` output: `tools/gen_a64_golden.py`).
* `arm64/A64Asm.kt` – word buffer, labels, branch fix-ups (range-checked).
* `arm64/A64CodeGen.kt` – IR → AArch64 (`VERSION = c2a-a64/2`, part of the cache key).
* `arm64/NativeProgram.kt` – ABI constants (`NativeLayout`), `NativeSegment`, `NativeProgram`, coverage report.
* `arm64/NativeProgramIo.kt` – canonical text index (`C2ANATIVE 1`) with strict validation when parsing.
* `arm64/A64Sim.kt` – AArch64 simulator for the emitted subset (decodes from bit patterns, independent of the encoder; unknown words fault).
* `arm64/NativeExecutor.kt` – dispatcher + `NativeBackend` interface + `A64SimBackend` (the only backend verified offline).

## Segment ABI

Each segment is one position-independent function `u64 seg(State* x0, Helpers* x1)`; callee-saved x19..x22/x29/x30 are preserved.
State block (little endian, offsets in bytes): `gpr[32]` 0, `lr` 256, `ctr` 264, `cr` 272 (u32), `ca` 280 (0/1), `resvAddr` 288, `resvValid` 296,
`nextPc` 312, `faultKind` 320 (= `FaultKind.ordinal+1`), `faultAddr` 328, `faultStep` 336 (0-based step index in the segment).
Return value 0 = normal (next guest pc in `nextPc`), 1 = guest fault. Guest memory is never accessed directly: loads/stores call helper-table
entries 0..7 (load/store × 1/2/4/8 bytes) which apply the guest memory model (big endian, natural alignment, region permissions, 32-bit EA truncation)
and return `x1 = 0 | faultKind+1`; on a fault the helper stores the fault address into the state block (`faultAddr`) itself. Helpers use the plain C calling convention (`struct {u64 value; u64 status;} load(u64 ea)`, `... store(u64 ea, u64 value)`) so they can be C++ functions. Fault paths are out-of-line stubs, so the hot path has one `cbnz` after each helper call.

## Exactness rules (checked, not assumed)

* A segment is a run of consecutive compilable steps of one IR block (+ its terminator when everything up to it is compilable). It runs only when
  `steps already executed + segment steps <= maxSteps`; otherwise the dispatcher single-steps in the interpreter, so STEP_LIMIT stops at exactly the same instruction as the reference.
* Each op writes its result into the state block as soon as it is computed and checks faults before writing, so a fault leaves exactly the partial effects of the reference
  (`pc` = faulting instruction, steps = faulting step included, update-form base not modified, reservation not cleared).
* CTR is decremented and stored even when a conditional branch is not taken; `blr`/`bctr` read the target before the decrement and before LK sets LR (same order as the IR executor).
* Not compiled (stay in the counted interpreter fallback, reported in `coverage`): floating point (`floating-point`), FPSCR access (`fpscr`), `sc` host calls (`host-call`), unmodelled instructions (`unsupported-instruction`).

## Package integration

`native-arm64.bin` + `native-arm64.index` are artifacts of the Converted Game Package (`c2a-cgp/3`); the manifest binds them by SHA-256 (`nativeCodeSha256`, `nativeIndexSha256`),
records `nativeCodegen`, `nativeSegments`, `nativeSteps` (native/total guest steps). The cache key includes the generator version. The Final Conversion Validator adds:
`target-architecture` (native present), `native-loadable` (index parses, ranges fit), `native-reproducible` (re-generation from the packaged program gives identical code and index),
`native-differential` (generated code vs reference interpreter: stop, exit, detail, steps, registers, memory digest, output). Any mismatch is a FAIL, never a warning.

## On-device runtime (Session 9, optional build, unverified on hardware)

`app/src/main/cpp`: `c2a_runtime.{h,cpp}` (pure C++: guest memory model identical to `GuestMemory`, helper table, `CodeBuffer` = anonymous mmap RW → copy → `__builtin___clear_cache` → mprotect RX,
never a file-backed executable mapping), `c2a_jni.cpp` (`NativeBridge.nativeLoad/nativeRun/nativeFree`), `CMakeLists.txt`. Kotlin: `NativeBridge` + `JniNativeBackend` (implements `NativeBackend`, so the
dispatcher, step budget, fault decoding and fallback are the same verified Kotlin code as with the simulator). Guest regions are passed as `byte[]` and pinned with `GetPrimitiveArrayCritical` per
segment call; state is exchanged as a `long[48]`. This is deliberately simple (one JNI call per segment); a native multi-segment dispatch loop and direct-buffer guest memory come after the first device result.

Build: off by default. `gradle :app:assembleDebug -Pc2a.native=true [-Pc2a.ndk=<version>]` (needs `cmake;3.22.1` + NDK). CI: `native-host-test` (builds and runs the C++ runtime tests with ASan/UBSan on the runner)
and `build-apk-native` (non-blocking) which also checks that `lib/arm64-v8a/libc2a_native.so` is in the APK. In the app, **Converted games → "Run ARM64 (device)"** runs the package's generated code natively and
prints whether the result is IDENTICAL to the reference interpreter. That button is the first real hardware verification.
`tools/preflight.py` checks that the C++ constants (layout, fault codes) equal `NativeLayout.kt`/`FaultKind`.

Finding during this work: `GuestMemory.find` compared `addr + len <= end` in signed arithmetic, so addresses within `len` of 2^63 picked a wrong region and indexed outside its array (exception instead of a guest fault).
Fixed in Kotlin and C++ (unsigned bounds check); regression tests in `GuestMemoryEdgeTest` and `tools/native_host_test.cpp`.

## Verification status

| Evidence | Result |
|---|---|
| Encoder vs `llvm-mc` (131 forms) | all equal |
| Disassembly of all code generated for 900 random programs (383,760 words) by `llvm-mc --disassemble` | 0 invalid words |
| Differential: every `DifferentialTest` program (hand-written, edge matrices, 900 random + 900 random 32-bit-EA programs) runs interpreter vs IR vs generated code | identical |
| `NativeCodeGenTest`, `NativePackageTest` (hand-computed values, exact fault/step-limit behaviour, index round-trip and damage rejection, tamper/forgery detection) | pass |
| Mutation check of the generator (16 mutants) | 13 killed; 3 survived: `srad` clamp `LS`↔`LO` (equivalent at n = 63), terminator step index (equivalent: terminators cannot fault), redundant mask after `rev16` in `stNwbrx` (dead code, removed) |

## Not verified / known limits

* **Nothing has run on ARM64 hardware.** The simulator was written from the Arm architecture rules by the same author as the encoder; the encoder is cross-checked against LLVM, the simulator is not.
* The on-device C++/JNI backend exists but **has never been built with the NDK or run on a device** (host test only, x86-64, with hand-written C++ "segments" and a 6-byte x86 stub for the mmap path). It is not part of the default APK.
  The default Run uses the IR runtime, which is faster today.
* Every segment returns to the dispatcher (no block chaining, no register caching, state in memory): correctness first; performance work comes after the hardware path exists.
* Floating point is not compiled yet.
