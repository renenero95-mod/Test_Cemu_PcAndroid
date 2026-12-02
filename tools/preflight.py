#!/usr/bin/env python3
"""Cheap fail-fast repo checks (run first in CI, and locally before zipping). Stdlib only.

Repository policy: game binaries such as .xex are not committed to Git. This does not
restrict local user-selected inputs or static XEX parser/analyzer implementation.

Checks: required files, JSON validity, manifest integrity, pinned versions, ABI policy,
forbidden/large files, obvious secrets, workflow action pinning, PROJECT_PROGRESS.md sections.
"""
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
import update_manifest  # noqa: E402

REQUIRED = [
    "AI_START_PROMPT.md", "AI_DEVELOPMENT_RULES.md", "ARCHITECTURE.md", "BUILD_AND_CI.md",
    "CONSOLE2ANDROID_MASTER_PLAN.md", "DEVELOPMENT_ROADMAP.md", "README.md", "TESTING_AND_VALIDATION.md",
    "PROJECT_PROGRESS.md", "PACKAGE_MANIFEST.json", ".github/workflows/android-ci.yml",
    "settings.gradle.kts", "build.gradle.kts", "gradle.properties", "gradle/libs.versions.toml",
    "core/build.gradle.kts", "app/build.gradle.kts", "app/src/main/AndroidManifest.xml",
    "docs/PHASE0_DEPENDENCY_AUDIT.md", "docs/dependencies.json",
    "CHECK.md", "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "core/src/main/kotlin/dev/console2android/core/xex/XexIdentifiers.kt",
    "core/src/main/kotlin/dev/console2android/core/xex/XexHeaderProbe.kt",
    "core/src/main/kotlin/dev/console2android/core/xex/XexReferenceCheck.kt",
    "core/src/main/kotlin/dev/console2android/core/xex/SourceAnalyzer.kt",
    "core/src/test/kotlin/dev/console2android/core/xex/XexIdentifiersTest.kt",
    "core/src/test/kotlin/dev/console2android/core/xex/XexAnalysisTest.kt",
    "app/src/main/kotlin/dev/console2android/app/XexIdentifierStore.kt",
    "core/src/main/kotlin/dev/console2android/core/library/SourceLibrary.kt",
    "core/src/main/kotlin/dev/console2android/core/library/JobStore.kt",
    "core/src/test/kotlin/dev/console2android/core/library/SourceLibraryTest.kt",
    "core/src/test/kotlin/dev/console2android/core/library/JobStoreTest.kt",
    "docs/LIBRARY_AND_JOBS.md",
    "core/src/main/kotlin/dev/console2android/core/ppc/PpcDecoder.kt",
    "core/src/main/kotlin/dev/console2android/core/ppc/PpcInterpreter.kt",
    "core/src/main/kotlin/dev/console2android/core/ppc/GuestMachine.kt",
    "core/src/main/kotlin/dev/console2android/core/ppc/PpcAsm.kt",
    "core/src/main/kotlin/dev/console2android/core/fx1/Fx1.kt",
    "core/src/main/kotlin/dev/console2android/core/fx1/Fx1Samples.kt",
    "core/src/main/kotlin/dev/console2android/core/ir/Ir.kt",
    "core/src/main/kotlin/dev/console2android/core/ir/PpcTranslator.kt",
    "core/src/main/kotlin/dev/console2android/core/ir/IrExecutor.kt",
    "core/src/main/kotlin/dev/console2android/core/ir/IrText.kt",
    "core/src/main/kotlin/dev/console2android/core/convert/ConvertedPackage.kt",
    "core/src/main/kotlin/dev/console2android/core/convert/PackageValidator.kt",
    "core/src/main/kotlin/dev/console2android/core/convert/Pipeline.kt",
    "core/src/main/kotlin/dev/console2android/core/convert/Fx1Stages.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcInterpreterTest.kt",
    "core/src/test/kotlin/dev/console2android/core/ir/DifferentialTest.kt",
    "core/src/test/kotlin/dev/console2android/core/ir/IrTextTest.kt",
    "core/src/test/kotlin/dev/console2android/core/PipelineTest.kt",
    "docs/FX1_PIPELINE.md",
    "docs/XISO.md",
    "core/src/main/kotlin/dev/console2android/core/xex/XexFormatInfo.kt",
    "core/src/main/kotlin/dev/console2android/core/xex/XexPayloadReport.kt",
    "core/src/main/kotlin/dev/console2android/core/pe/PeImage.kt",
    "core/src/main/kotlin/dev/console2android/core/pe/PpcCoverage.kt",
    "core/src/test/kotlin/dev/console2android/core/pe/PeAndPayloadTest.kt",
    "core/src/test/kotlin/dev/console2android/core/xex/XexFormatInfoTest.kt",
    "core/src/main/kotlin/dev/console2android/core/xiso/Xiso.kt",
    "core/src/main/kotlin/dev/console2android/core/xiso/ByteSource.kt",
    "core/src/test/kotlin/dev/console2android/core/xiso/XisoTest.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa2Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa3Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa4Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa5Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa6Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa7Test.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/PpcIsa8Test.kt",
    "core/src/main/kotlin/dev/console2android/core/pe/PeLoader.kt",
    "core/src/test/kotlin/dev/console2android/core/pe/PeLoaderTest.kt",
    "core/src/main/kotlin/dev/console2android/core/ppc/FpRef.kt",
    "core/src/main/kotlin/dev/console2android/core/ir/FpIr.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/A64.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/A64Asm.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/A64Sim.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/A64CodeGen.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/NativeProgram.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/NativeProgramIo.kt",
    "core/src/main/kotlin/dev/console2android/core/arm64/NativeExecutor.kt",
    "core/src/test/kotlin/dev/console2android/core/arm64/A64GoldenTest.kt",
    "core/src/test/kotlin/dev/console2android/core/arm64/A64GoldenData.kt",
    "core/src/test/kotlin/dev/console2android/core/arm64/A64SimTest.kt",
    "core/src/test/kotlin/dev/console2android/core/arm64/NativeCodeGenTest.kt",
    "core/src/test/kotlin/dev/console2android/core/arm64/NativePackageTest.kt",
    "tools/gen_a64_golden.py",
    "docs/NATIVE_BACKEND.md",
    "docs/PE_PIPELINE.md",
    "core/src/main/kotlin/dev/console2android/core/convert/GuestImage.kt",
    "core/src/main/kotlin/dev/console2android/core/convert/SourceImages.kt",
    "core/src/test/kotlin/dev/console2android/core/PePipelineTest.kt",
    "core/src/main/kotlin/dev/console2android/core/pe/PeImports.kt",
    "core/src/test/kotlin/dev/console2android/core/PeImportsTest.kt",
    "core/src/test/kotlin/dev/console2android/core/PackageQuotaTest.kt",
    "app/src/main/cpp/c2a_runtime.h", "app/src/main/cpp/c2a_runtime.cpp", "app/src/main/cpp/c2a_jni.cpp", "app/src/main/cpp/CMakeLists.txt",
    "tools/native_host_test.cpp",
    "app/src/main/kotlin/dev/console2android/app/NativeBridge.kt",
    "core/src/test/kotlin/dev/console2android/core/ppc/GuestMemoryEdgeTest.kt",
]
PROGRESS_SECTIONS = ["## Completed", "## Remaining", "## Blockers and decisions", "## Verification status"]
FORBIDDEN_EXT = {".xex", ".xbe", ".iso", ".stfs", ".keystore", ".jks", ".p12", ".pem", ".apk", ".aab"}
MAX_BYTES = 50 * 1024 * 1024
SECRET_PATTERNS = [
    re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    re.compile(r"ghp_[A-Za-z0-9]{36}"),
    re.compile(r"github_pat_[A-Za-z0-9_]{50,}"),
    re.compile(r"AKIA[0-9A-Z]{16}"),
]
TEXT_EXT = {".md", ".kt", ".kts", ".xml", ".yml", ".yaml", ".json", ".toml", ".properties", ".py", ".txt", ""}

errors, notes = [], []


def err(msg):
    errors.append(msg)


def check_native_layout():
    """The C++ runtime's state-block layout and fault codes must equal NativeLayout.kt / FaultKind (a mismatch would corrupt guest state silently)."""
    h = open(os.path.join(ROOT, "app/src/main/cpp/c2a_runtime.h"), encoding="utf-8").read()
    kt = open(os.path.join(ROOT, "core/src/main/kotlin/dev/console2android/core/arm64/NativeProgram.kt"), encoding="utf-8").read()
    names = {"kGpr": "GPR", "kLr": "LR", "kCtr": "CTR", "kCr": "CR", "kCa": "CA", "kResvAddr": "RESV_ADDR", "kResvValid": "RESV_VALID", "kNextPc": "NEXT_PC",
             "kFaultKind": "FAULT_KIND", "kFaultAddr": "FAULT_ADDR", "kFaultStep": "FAULT_STEP", "kStateSize": "SIZE",
             "kHelperLoad": "HELPER_LOAD", "kHelperStore": "HELPER_STORE", "kHelperCount": "HELPER_COUNT"}
    for cpp, ktn in names.items():
        a = re.search(r"constexpr int %s = (\d+);" % cpp, h)
        b = re.search(r"const val %s = (\d+)" % ktn, kt)
        if not a or not b or a.group(1) != b.group(1):
            err(f"native layout mismatch: {cpp} (C++) vs NativeLayout.{ktn} (Kotlin)")
    gm = open(os.path.join(ROOT, "core/src/main/kotlin/dev/console2android/core/ppc/GuestMachine.kt"), encoding="utf-8").read()
    kinds = re.search(r"enum class FaultKind \{(.*?)\}", gm, re.S).group(1)
    kinds = [k for k in re.findall(r"\b([A-Z][A-Z_0-9]+)\b", re.sub(r"/\*\*.*?\*/", "", kinds, flags=re.S))]
    cpp_kinds = re.findall(r"\bk([A-Z][A-Za-z]+) = (\d+)", h[h.index("enum FaultCode"):])
    cpp_kinds = [(n, int(v)) for n, v in cpp_kinds if n != "NoFault"]
    want = [(k.replace("_", "").lower(), i + 1) for i, k in enumerate(kinds)]
    got = [(n.lower(), v) for n, v in cpp_kinds]
    if want != got:
        err(f"native fault-code mismatch: FaultKind {want} vs C++ {got}")


def main():
    check_native_layout()
    for rel in REQUIRED:
        p = os.path.join(ROOT, rel)
        if not os.path.isfile(p) or os.path.getsize(p) == 0:
            err(f"missing or empty required file: {rel}")

    files = list(update_manifest.project_files(ROOT))
    for rel in files:
        p = os.path.join(ROOT, rel)
        ext = os.path.splitext(rel)[1].lower()
        if ext in FORBIDDEN_EXT:
            err(f"repository hygiene: do not commit binary/input file ({ext}): {rel}; local static analysis is allowed")
        if os.path.getsize(p) > MAX_BYTES:
            err(f"file too large (>50MB): {rel}")
        if ext in TEXT_EXT:
            try:
                text = open(p, encoding="utf-8").read()
            except UnicodeDecodeError:
                err(f"not valid UTF-8: {rel}")
                continue
            if rel != "tools/preflight.py":
                for pat in SECRET_PATTERNS:
                    if pat.search(text):
                        err(f"possible secret in {rel}")
            if ext == ".json":
                try:
                    json.loads(text)
                except ValueError as e:
                    err(f"invalid JSON {rel}: {e}")

    # manifest integrity
    mp = os.path.join(ROOT, "PACKAGE_MANIFEST.json")
    if os.path.isfile(mp):
        recorded = {f["path"]: f["sha256"] for f in json.load(open(mp, encoding="utf-8")).get("files", [])}
        actual = {f["path"]: f["sha256"] for f in update_manifest.build(ROOT)["files"]}
        if recorded != actual:
            diff = sorted(set(recorded) ^ set(actual)) + sorted(k for k in recorded.keys() & actual.keys() if recorded[k] != actual[k])
            err("PACKAGE_MANIFEST.json out of date (run tools/update_manifest.py): " + ", ".join(diff[:8]))

    # pinned versions
    toml = open(os.path.join(ROOT, "gradle/libs.versions.toml"), encoding="utf-8").read()
    for line in toml.splitlines():
        code = line.split("#", 1)[0]
        m = re.match(r'\s*\w+\s*=\s*"([^"]*)"\s*$', code)
        if m and (m.group(1) in ("latest", "") or "+" in m.group(1) or m.group(1).startswith("[")):
            err(f"unpinned version in libs.versions.toml: {line.strip()}")
    for rel in ("app/build.gradle.kts", "core/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts"):
        t = open(os.path.join(ROOT, rel), encoding="utf-8").read()
        if re.search(r'["\'][^"\']*:(latest\.[a-z]+|\+)["\']', t):
            err(f"dynamic dependency version in {rel}")

    # ABI policy: only arm64-v8a for the primary target
    app = open(os.path.join(ROOT, "app/build.gradle.kts"), encoding="utf-8").read()
    abis = re.findall(r'abiFilters\s*\+?=\s*(?:listOf\()?\s*"([^"]+)"', app)
    if abis != ["arm64-v8a"]:
        err(f"abiFilters must be exactly arm64-v8a for now, found {abis}")

    # workflow: every action reference carries an explicit version
    wf = open(os.path.join(ROOT, ".github/workflows/android-ci.yml"), encoding="utf-8").read()
    for m in re.finditer(r"uses:\s*(\S+)", wf):
        if "@" not in m.group(1):
            err(f"workflow action without version: {m.group(1)}")
    if "permissions:" not in wf:
        err("workflow must declare explicit permissions")
    try:
        import yaml  # optional
        yaml.safe_load(wf)
    except ImportError:
        notes.append("PyYAML not available: workflow syntax not parsed")
    except Exception as e:  # noqa: BLE001
        err(f"workflow YAML invalid: {e}")

    # wrapper version must match the Gradle version used by CI
    wp = os.path.join(ROOT, "gradle/wrapper/gradle-wrapper.properties")
    m_ci = re.search(r'GRADLE_VERSION:\s*"([^"]+)"', wf)
    if os.path.isfile(wp) and m_ci:
        m_w = re.search(r"gradle-([0-9.]+)-(?:bin|all)\.zip", open(wp, encoding="utf-8").read())
        if not m_w or m_w.group(1) != m_ci.group(1):
            err(f"gradle-wrapper.properties version ({m_w.group(1) if m_w else '?'}) != CI GRADLE_VERSION ({m_ci.group(1)})")
    gw = os.path.join(ROOT, "gradlew")
    if os.path.isfile(gw) and not os.access(gw, os.X_OK):
        err("gradlew is not executable")

    # progress file structure
    pp = os.path.join(ROOT, "PROJECT_PROGRESS.md")
    if os.path.isfile(pp):
        t = open(pp, encoding="utf-8").read()
        for s in PROGRESS_SECTIONS:
            if s not in t:
                err(f"PROJECT_PROGRESS.md missing section: {s}")

    for n in notes:
        print("note:", n)
    if errors:
        print(f"PREFLIGHT FAILED ({len(errors)} problem(s)):")
        for e in errors:
            print(" -", e)
        sys.exit(1)
    print(f"PREFLIGHT OK ({len(files)} files checked)")


if __name__ == "__main__":
    main()
