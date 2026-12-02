# Source library and job store (Phase 2, first slice)

Status: **implemented in `:core` (JVM-tested) and wired in the app UI (typechecked against stubs, not built here)**.

## Source library (`SourceLibrary`)
- Layout under `<filesDir>/c2a/`: `sources/<sha256>.bin` (read-only), `library/<sha256>.properties`, `tmp/` (in-flight copies).
- Import = one streaming pass: copy to `tmp/*.part` while hashing (bounded memory, any file size), then atomic rename. Identity is the
  SHA-256 of the stored bytes, so the same file is never stored twice. Failure/cancel/IO error leaves no partial file; leftovers are
  deleted at startup. Free-space floor 64 MiB, re-checked every 8 MiB. Names are sanitised metadata only (never used as paths).
- `verify()` re-hashes the stored copy; `remove()` is user-initiated. Corrupt/orphan index entries are skipped, never thrown.
- Format detection: XEX2/XEX1 by magic via `XexHeaderProbe`, `C2AFX1` by its own magic; everything else is `UNKNOWN` (accepted, not rejected).
- Android: files are picked with the Storage Access Framework (no storage permission); `allowBackup=false`.

## Jobs (`JobFactory`, `JobStore`)
- `JobFactory.create` builds a `QUEUED` job from a library entry; `backend = "unselected"` because the backend is open decision D2.
  User XEX reference fingerprints + comparison are attached as metadata (never cache-key inputs).
- `JobStore` persists each job atomically as a `.properties` file (all fields round-trip, incl. checkpoints and reference summary);
  raw XEX values are never written. Jobs run through the C2A-FX1 proof-of-concept pipeline (see `docs/FX1_PIPELINE.md`); each job also has a work directory `<root>/work/<jobId>/` that is deleted with the job.

## Not implemented
Quotas/eviction policy, resumable imports. (Flagging of removed sources, the mode picker and XISO detection exist - see below and docs/XISO.md.)
Imports show progress text (bytes copied) and can be cancelled.

## XEX details (information only)
`XexFormatInfo` interprets three documented XEX2 optional headers: file-format info (`0x3FF`: encryption and compression codes), entry point
(`0x10100`) and base address (`0x10201`). The Library tab's "XEX details" shows them. The payload is classified PLAIN / COMPRESSED / ENCRYPTED / UNKNOWN and the
conversion pipeline names that class in its `FORMAT-UNSUPPORTED` message. Title ID / media ID / module name are shown as experimental read-outs of documented optional headers. Nothing is decrypted or decompressed. Layout validated on synthetic files only.

## Storage
Library files (sources), converted packages (cache, rebuildable) and job work directories are accounted separately (Settings tab). "Clear converted packages" and
"Clear finished-job files" never touch sources; paused/running jobs keep their checkpoint files. A job whose source was removed is flagged and cannot run.

## Payload report (XEX2 in the clear only)
"XEX details" also appends `XexPayloadReport` (core/xex): if the file-format info says *not encrypted and not compressed*, the PE image at the header's data offset
is parsed (`core/pe/PeImage.kt`, header byte order auto-detected) and every code section is decoded word by word against the modelled PowerPC subset (`PpcCoverage`):
percentage supported plus the most frequent unsupported opcodes. This is a static upper bound (data words inside code count as unsupported) and tells which instruction
groups (FP, VMX, ...) are still missing. **Encrypted or compressed payloads are not read at all**; nothing is decrypted, decompressed, relocated, imported or executed.
Layout assumptions (memory-layout image, VA preferred over raw pointer) are unconfirmed for real files; synthetic images only.
The report ends with a "Static mapping" line from `PeLoader` (core/pe): sections are laid out at their preferred base with permissions from the section flags (W^X, overlap, 4 GiB and size caps enforced),
or the image is *refused with a reason*. No relocations/imports; the loader is not wired into the conversion pipeline yet. Loaded images run with 32-bit effective addresses (`GuestMemory.addr32`, opt-in; the FX1 container keeps 64-bit): basis is a secondary source, unconfirmed on real hardware.
