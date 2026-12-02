// Native runtime for Console2Android's generated AArch64 code (see docs/NATIVE_BACKEND.md).
// Pure C++ (no JNI) so the memory model and the dispatch mechanics can be tested on any host.
// NOT verified on Android hardware. The layout constants below MUST equal core/.../arm64/NativeProgram.kt (checked by tools/preflight.py).
#pragma once
#include <cstddef>
#include <cstdint>

namespace c2a {

// ---- state block layout (bytes) = NativeLayout.kt ----
constexpr int kGpr = 0;
constexpr int kLr = 256;
constexpr int kCtr = 264;
constexpr int kCr = 272;
constexpr int kCa = 280;
constexpr int kResvAddr = 288;
constexpr int kResvValid = 296;
constexpr int kNextPc = 312;
constexpr int kFaultKind = 320;
constexpr int kFaultAddr = 328;
constexpr int kFaultStep = 336;
constexpr int kStateSize = 384;
constexpr int kHelperLoad = 0;
constexpr int kHelperStore = 4;
constexpr int kHelperCount = 8;

// ---- fault codes = FaultKind.ordinal + 1 ----
enum FaultCode : uint64_t {
    kNoFault = 0, kUnmappedRead = 1, kUnmappedWrite = 2, kWriteToReadOnly = 3, kUnaligned = 4, kBadFetch = 5, kArithmetic = 6, kUnsupportedFpMode = 7,
};

struct Region {
    int64_t base;
    int64_t size;
    uint8_t* data;
    bool writable;
};

// Returned in x0/x1 by the C calling convention (16-byte struct of two integers).
struct R {
    uint64_t value;
    uint64_t status;
};

struct Context {
    const Region* regions;
    size_t count;
    bool addr32;
    uint8_t* state;  // kStateSize bytes
};

// Guest memory model, bit-for-bit the semantics of GuestMemory.kt (effective-address truncation, natural alignment, region bounds, permissions, big endian).
R guest_load(const Context& ctx, uint64_t a, int bytes);
R guest_store(const Context& ctx, uint64_t a, uint64_t value, int bytes);

struct HelperTable {
    void* fn[kHelperCount];
};
const HelperTable* helper_table();

using SegmentFn = uint64_t (*)(uint8_t* state, const HelperTable* helpers);

// Runs one segment: helpers see `ctx` through a thread-local pointer for the duration of the call. Returns the segment's status (0 = normal, 1 = guest fault).
uint64_t run_segment(SegmentFn fn, const Context& ctx);

// Anonymous RW mapping -> copy -> mprotect RX (never a file-backed executable mapping).
class CodeBuffer {
public:
    CodeBuffer() = default;
    ~CodeBuffer();
    CodeBuffer(const CodeBuffer&) = delete;
    CodeBuffer& operator=(const CodeBuffer&) = delete;
    // Returns nullptr on success, otherwise a static error text.
    const char* load(const uint8_t* code, size_t size);
    SegmentFn entry(size_t offset) const;
    size_t size() const { return size_; }

private:
    void* mem_ = nullptr;
    size_t map_size_ = 0;
    size_t size_ = 0;
};

}  // namespace c2a
