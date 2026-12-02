# C2A-FX1 conversion pipeline (Phase 3, proof of concept)

Status: **implemented in `:core` (JVM-tested, differential + mutation checked) and wired in the app (typechecked against stubs, not built here)**.
Scope: the project's own **synthetic** fixture container, `C2A-FX1`, holding a documented PowerPC 32-bit subset. It is **not** an Xbox 360
format. Real XEX1/XEX2 executables are **not converted** (the pipeline rejects them with `FORMAT-UNSUPPORTED`); they remain importable,
analysable and comparable with the XEX1/XEX2 reference identifiers. No protection is circumvented: nothing here decrypts or unlocks anything.

## Stages (`Fx1Stages.kt`, run by `JobRunner` in `Pipeline.kt`)
| State | Stage | Output hash chains to |
|---|---|---|
| VALIDATING | source kind is C2AFX1, size bound, stored copy re-hashed | source SHA-256 |
| ANALYZING | strict parse of the container (structured `FX1-*` events) | image hash (entry + code + data) |
| EXTRACTING | writes `code.bin`, `data.bin` to the job work dir | extract hash |
| TRANSLATING | `PpcTranslator` -> C2A-IR text (`program.c2air`) | SHA-256 of the IR text |
| PACKAGING | content-addressed package `packages/<cacheKey>/`; cache hit reuses an intact package | cache key + program hash |
| FINAL_VALIDATION | `PackageValidator` (always re-run, never reused) | status + FCV |

`RECOVERING` is optional and not used yet (the interpreter fallback is explicit and counted at run time).

## Rules enforced by the runner
- Job is persisted after every transition; a paused or interrupted job resumes from verified checkpoints, which are re-checked
  against the files on disk (`CHECKPOINT-STALE` otherwise). Same input + same tool version = reuse; anything else re-runs.
- STRICT rejects partial results (any unsupported instruction / external branch target) -> `STRICT-PARTIAL`; BALANCED/EXPERIMENTAL continue
  and report them; execution later stops explicitly at the unsupported instruction, never approximates it.
- READY only through `ConversionJob.complete(fcv)`; a FAIL from the validator makes the job FAILED. Exceptions become `STAGE-EXCEPTION`
  (class name only). Cancel / pause are cooperative between stages.
- Cache key = `sha256("c2a-cache/1|source|translator|irFormat|mode")`. A corrupt cached package is deleted and rebuilt, never trusted.
- `report.txt` / `report.json` are written to the job work dir (`jobs` work area); XEX reference values appear only as length + fingerprint.

## Final Conversion Validator checks (`PackageValidator`)
manifest, tool versions, cache key, artifact hashes, IR loadable, reproducible (re-translation gives identical program), dependency closure
(no dangling direct branch targets), unresolved operations (mandatory in STRICT), differential smoke test (reference interpreter vs.
package runtime: registers, memory, output, exit code, steps), optional XEX reference check. `status.properties` carries
`scope=synthetic-fixture-checks`: the status says what these checks exercised, **not** that any game works.

## Runtime
`PackageRuntime` runs the program in the C2A-IR executor with the interpreter as an explicit, counted fallback. Host calls: print-int, exit.
No graphics, audio, input, filesystem or network. Guest memory is bounds- and permission-checked.

## Known limits
Instruction subset only: add subf and or xor mulli mullw mulld neg extsb extsh cntlzw slw srw rlwinm, addi addis ori xori xoris oris andi. andis., lwz stw lbz lhz lha stb sth + indexed forms (natural alignment required), cmp, b/bc/bclr/bcctr, mfspr/mtspr LR/CTR, sc. Indirect branches (bctr) are not followed statically: their targets run through the explicit, counted interpreter fallback. Not modelled: carry/overflow forms, divides, update-form loads/stores, FP/VMX. `mullw` stores the full signed 64-bit product of the low words (upper half architecturally irrelevant for 32-bit code). No native ARM64 emission;
no real XEX loading/sections/imports/kernel; performance not measured. The sample (`Fx1Samples.sumAndDouble`) sums 1..10, calls a
subroutine and prints `110, 55`.

## Modelled PowerPC subset (64-bit mode semantics)
Authoritative list: KDoc of `ppc/PpcDecoder.kt`. Everything else decodes to `Unsupported` and stops execution explicitly (never approximated).
- ISA 1: addi/addis/ori/add/subf/and/or, lwz/stw, compares, branches (b/bc/bclr), mfspr/mtspr LR+CTR, sc (host calls).
- ISA 2: mulli/mullw/mulld, xor + logical immediates, neg/extsb/extsh/cntlzw, slw/srw, rlwinm, byte/half loads+stores (D and indexed), bcctr.
- ISA 3: update-form loads/stores (D and indexed; rA=0 and load rA=rD are invalid forms), divw/divwu, and the XER[CA] family
  (addic/addic./subfic/addc/adde/addze/subfc/subfe, srawi/sraw). Only CA of XER is modelled (`PpcState.ca`); mfspr/mtspr XER stay unsupported.
  Choices where the architecture leaves results undefined: division by zero and INT_MIN/-1 raise `GuestFault ARITHMETIC`; the upper word of a divw
  result is the sign extension (divwu: zero extension); Rc=1 on divw/divwu and all OE=1 forms are Unsupported.
- ISA 4: nor/nand/andc/orc/eqv, extsw, rlwnm/rlwimi, mulhw/mulhwu (Rc=1 unsupported; high word sign/zero-extended = model choice), 64-bit compares (L=1),
  doubleword and algebraic-word accesses ld/ldu/lwa/std/stdu and indexed forms (natural 8-byte alignment required, otherwise `UNALIGNED` fault; stricter than some real cores).
- ISA 5: rldicl/rldicr/rldic/rldimi/rldcl/rldcr, sld/srd/srad/sradi (amount = 7 bits, >= 64 gives 0 / sign fill), cntlzd, divd/divdu (same fault rule as divw; Rc=1 unsupported),
  mulhd/mulhdu (fully defined), lmw/stmw (lmw with rA in the loaded range is an invalid form; a fault mid-way leaves the earlier registers updated, exactly like sequential loads).
- ISA 8: `mtspr XER` (only bit 29 -> CA; all other XER bits ignored) and a **minimal FPSCR** (`PpcState.fpscr`, 32-bit, bit 0 = MSB): `mffs` (FPR = 0xFFF80000_<fpscr>), `mtfsf`, `mtfsfi`, `mtfsb0`, `mtfsb1`, Rc=1 copies FPSCR field 0 to CR1 (L/W forms unsupported; `mcrfs` unsupported).
  Model choices: FP arithmetic NEVER updates FPSCR (no sticky/status bits, no FPRF); FEX/VX (derived) are never stored; a write that would leave RN, NI or any exception-enable bit (low byte) non-zero raises `GuestFault(UNSUPPORTED_FP_MODE)` and leaves FPSCR unchanged, because rounding modes/traps are not modelled (never silently ignored).
- ISA 7: condition-register bit ops (crand/crandc/creqv/crnand/crnor/cror/crorc/crxor, bit 0 = CR0[LT]), mcrf, mfcr, mtcrf (mfocrf/mtocrf forms unsupported), `mfspr XER` (only CA, at bit 29, is modelled; every other XER bit reads 0; `mtspr XER` unsupported),
  sync/eieio/isync/dcbf/dcbst/dcbt/dcbtst/icbi as no-ops (IR `hint`; `dcbz` unsupported), byte-reversed lhbrx/lwbrx/ldbrx/sthbrx/stwbrx/stdbrx (natural alignment still required),
  lwarx/ldarx/stwcx./stdcx.: **single-processor reservation model** — one reservation (address) in `PpcState`, set by lwarx/ldarx, consumed by *any* stwcx./stdcx.; the store happens only if the address matches; CR0 = EQ on success, 0 otherwise (XER[SO] is not modelled).
  Model choices: ordinary stores do not cancel a reservation; a failing store-conditional does not check alignment. IR `c2air/7`.
- ISA 6 (floating point, FPR = raw 64-bit patterns in `PpcState.fpr`): lfs/lfd/stfs/stfd (+update, +indexed), fadd/fsub/fmul/fdiv/fsqrt/fmadd/fmsub/fnmadd/fnmsub (double and single, fused ops use a single rounding),
  fsel, fmr/fneg/fabs/fnabs, frsp, fctiw/fctiwz/fctid/fctidz/fcfid, fcmpu/fcmpo. **Not modelled:** FPSCR (so mffs/mtfsf/..., Rc=1 forms, exceptions and rounding modes are unsupported/ignored: always nearest-even, never trapping),
  fres/frsqrte, VMX. Model choices where the architecture is open (see `ppc/FpRef.kt`): NaN results are host-independent (first NaN operand in order A,B,C quieted - the order is an assumption -, else default NaN 0x7FF8...);
  single ops round operands to single; fctiw* leave 0xFFF80000 in the upper word; NaN converts to the most negative integer; fcmpo behaves as fcmpu (no FPSCR). `Math.fma` is used for fused ops (needs a Java 9+ runtime API on the device).
IR format `c2air/6` (ops `fld`, `fst`, `fbin`, `ffma`, `fun`, `fsel`, `fcmp`, plus `cry`, `sra`, `div`/`div64`, `ldu`, `stu`, `rlwn`, `rlwi`, `cmp64`, `rot64`, `sh64`, 8-byte `ldx`/`stx`) - cache keys change with it.
