// Host test (x86-64 / ARM64 Linux) of app/src/main/cpp/c2a_runtime.cpp: guest memory model and dispatch mechanics.
// Build & run: g++ -std=c++17 -Wall -Wextra -Iapp/src/main/cpp tools/native_host_test.cpp app/src/main/cpp/c2a_runtime.cpp -o /tmp/c2a_host_test && /tmp/c2a_host_test
// It does NOT execute generated AArch64 code on x86 (it runs hand-written C++ "segments" and a tiny machine-code stub for the mmap RW->RX path).
#include <cstdio>
#include <cstring>
#include <vector>

#include "c2a_runtime.h"

using namespace c2a;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { std::printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #c); failures++; } } while (0)

static uint64_t rd64(const uint8_t* st, int off) { uint64_t v; std::memcpy(&v, st + off, 8); return v; }

struct Fixture {
    std::vector<uint8_t> ro = std::vector<uint8_t>(64), rw = std::vector<uint8_t>(64), high = std::vector<uint8_t>(32);
    Region regions[3];
    alignas(16) uint8_t state[kStateSize] = {};
    Fixture() {
        for (int i = 0; i < 64; i++) ro[i] = static_cast<uint8_t>(0x10 + i);
        regions[0] = Region{0x1000, 64, ro.data(), false};
        regions[1] = Region{0x2000, 64, rw.data(), true};
        regions[2] = Region{0x7FFFFFFFFFFFFFE0ll, 32, high.data(), true};
    }
    Context ctx(bool addr32 = false) { return Context{regions, 3, addr32, state}; }
};

static void test_loads() {
    Fixture f; Context c = f.ctx();
    R r = guest_load(c, 0x1000, 4); CHECK(r.status == 0 && r.value == 0x10111213ull);          // big endian
    r = guest_load(c, 0x1000, 8); CHECK(r.status == 0 && r.value == 0x1011121314151617ull);
    r = guest_load(c, 0x1002, 2); CHECK(r.status == 0 && r.value == 0x1213ull);
    r = guest_load(c, 0x1003, 1); CHECK(r.status == 0 && r.value == 0x13ull);
    r = guest_load(c, 0x1002, 4); CHECK(r.status == kUnaligned && rd64(f.state, kFaultAddr) == 0x1002);
    r = guest_load(c, 0x1004, 8); CHECK(r.status == kUnaligned);
    r = guest_load(c, 0x1001, 2); CHECK(r.status == kUnaligned);
    r = guest_load(c, 0x0FFC, 4); CHECK(r.status == kUnmappedRead && rd64(f.state, kFaultAddr) == 0x0FFC);
    r = guest_load(c, 0x1040, 4); CHECK(r.status == kUnmappedRead);        // first byte past the region
    r = guest_load(c, 0x103C, 4); CHECK(r.status == 0 && r.value == 0x4C4D4E4Full);  // last word
    // an access that would straddle the end is unmapped, not partially served
    r = guest_load(c, 0x1038, 8); CHECK(r.status == 0);
    r = guest_load(c, 0x1040 - 4, 8); CHECK(r.status == kUnaligned || r.status == kUnmappedRead);
}

static void test_stores() {
    Fixture f; Context c = f.ctx();
    R r = guest_store(c, 0x2000, 0x1122334455667788ull, 8); CHECK(r.status == 0);
    CHECK(f.rw[0] == 0x11 && f.rw[7] == 0x88);
    r = guest_store(c, 0x2008, 0xAABBCCDDEEFF0102ull, 4); CHECK(r.status == 0); CHECK(f.rw[8] == 0xEE && f.rw[11] == 0x02 && f.rw[12] == 0);   // low 4 bytes only
    r = guest_store(c, 0x2010, 0xFFFF1234ull, 2); CHECK(r.status == 0); CHECK(f.rw[0x10] == 0x12 && f.rw[0x11] == 0x34 && f.rw[0x12] == 0);
    r = guest_store(c, 0x2013, 0x1FFull, 1); CHECK(r.status == 0 && f.rw[0x13] == 0xFF);
    r = guest_store(c, 0x1000, 1, 4); CHECK(r.status == kWriteToReadOnly && rd64(f.state, kFaultAddr) == 0x1000 && f.ro[0] == 0x10);
    r = guest_store(c, 0x3000, 1, 4); CHECK(r.status == kUnmappedWrite);
    r = guest_store(c, 0x2001, 1, 4); CHECK(r.status == kUnaligned);   // alignment is checked before mapping/permission
    r = guest_store(c, 0x1001, 1, 4); CHECK(r.status == kUnaligned);
}

static void test_addr32_and_wrap() {
    Fixture f;
    Context c32 = f.ctx(true);
    R r = guest_load(c32, 0xFFFF'FFFF'0000'1000ull, 4); CHECK(r.status == 0 && r.value == 0x10111213ull);      // upper half ignored
    r = guest_load(c32, 0x1'0000'1002ull, 4); CHECK(r.status == kUnaligned && rd64(f.state, kFaultAddr) == 0x1002); // fault reports the truncated address
    Context c64 = f.ctx(false);
    r = guest_load(c64, 0xFFFF'FFFF'0000'1000ull, 4); CHECK(r.status == kUnmappedRead);
    // a region that ends at 2^63: accesses inside work, nothing outside may be reached through address wrap-around
    r = guest_load(c64, 0x7FFFFFFFFFFFFFE0ull, 8); CHECK(r.status == 0);
    r = guest_load(c64, 0x7FFFFFFFFFFFFFF8ull, 8); CHECK(r.status == 0);
    r = guest_load(c64, 0x7FFFFFFFFFFFFFFCull, 4); CHECK(r.status == 0);
    Context low{f.regions, 2, false, f.state};   // without the high region the same addresses are simply unmapped (used to index outside the region)
    r = guest_load(low, 0x7FFFFFFFFFFFFFF8ull, 8); CHECK(r.status == kUnmappedRead);
    r = guest_load(low, 0x7FFFFFFFFFFFFFFCull, 4); CHECK(r.status == kUnmappedRead);
    r = guest_store(low, 0x7FFFFFFFFFFFFFFCull, 1, 4); CHECK(r.status == kUnmappedWrite);
    r = guest_load(low, 0x8000000000000000ull, 4); CHECK(r.status == kUnmappedRead);
    r = guest_load(low, 0xFFFFFFFFFFFFFFFCull, 4); CHECK(r.status == kUnmappedRead);
}

// A hand-written "segment" following the ABI: loads a word, adds 1, stores it back, or faults on a bad address.
static uint64_t seg_inc(uint8_t* state, const HelperTable* h) {
    using Load = R (*)(uint64_t); using Store = R (*)(uint64_t, uint64_t);
    uint64_t ea; std::memcpy(&ea, state + kGpr + 8 * 3, 8);
    R v = reinterpret_cast<Load>(h->fn[kHelperLoad + 2])(ea);
    if (v.status) { std::memcpy(state + kFaultKind, &v.status, 8); uint64_t step = 0; std::memcpy(state + kFaultStep, &step, 8); return 1; }
    R s = reinterpret_cast<Store>(h->fn[kHelperStore + 2])(ea, v.value + 1);
    if (s.status) { std::memcpy(state + kFaultKind, &s.status, 8); uint64_t step = 1; std::memcpy(state + kFaultStep, &step, 8); return 1; }
    uint64_t next = 0xABCD; std::memcpy(state + kNextPc, &next, 8);
    return 0;
}

static void test_dispatch() {
    Fixture f; Context c = f.ctx();
    f.rw[0] = 0; f.rw[1] = 0; f.rw[2] = 0; f.rw[3] = 41;
    uint64_t ea = 0x2000; std::memcpy(f.state + kGpr + 24, &ea, 8);
    CHECK(run_segment(seg_inc, c) == 0); CHECK(f.rw[3] == 42); CHECK(rd64(f.state, kNextPc) == 0xABCD);
    ea = 0x9000; std::memcpy(f.state + kGpr + 24, &ea, 8);
    CHECK(run_segment(seg_inc, c) == 1); CHECK(rd64(f.state, kFaultKind) == kUnmappedRead && rd64(f.state, kFaultAddr) == 0x9000 && rd64(f.state, kFaultStep) == 0);
    ea = 0x1000; std::memcpy(f.state + kGpr + 24, &ea, 8);           // readable but read-only: the store faults at step 1
    CHECK(run_segment(seg_inc, c) == 1); CHECK(rd64(f.state, kFaultKind) == kWriteToReadOnly && rd64(f.state, kFaultStep) == 1);
}

static void test_code_buffer() {
    CodeBuffer b;
    CHECK(b.load(nullptr, 0) != nullptr);                       // empty refused
#if defined(__x86_64__)
    const uint8_t code[] = {0xB8, 0x07, 0x00, 0x00, 0x00, 0xC3, 0, 0};   // mov eax, 7 ; ret
    CHECK(b.load(code, sizeof code) == nullptr);
    CHECK(b.load(code, sizeof code) != nullptr);                // double load refused
    Fixture f; Context c = f.ctx();
    SegmentFn fn = b.entry(0); CHECK(fn != nullptr);
    CHECK(run_segment(fn, c) == 7);
    CHECK(b.entry(3) == nullptr && b.entry(8) == nullptr && b.entry(4) != nullptr);  // misaligned / out of range refused
#elif defined(__aarch64__)
    const uint32_t code[] = {0xD28000E0u, 0xD65F03C0u};         // mov x0, #7 ; ret
    CHECK(b.load(reinterpret_cast<const uint8_t*>(code), sizeof code) == nullptr);
    Fixture f; Context c = f.ctx();
    CHECK(run_segment(b.entry(0), c) == 7);
#endif
}

static void test_layout() {
    static_assert(kStateSize == 384 && kNextPc == 312 && kFaultStep == 336, "layout");
    static_assert(sizeof(R) == 16, "R must be returned in x0/x1");
    const HelperTable* t = helper_table();
    for (int i = 0; i < kHelperCount; i++) CHECK(t->fn[i] != nullptr);
}

int main() {
    test_loads(); test_stores(); test_addr32_and_wrap(); test_dispatch(); test_code_buffer(); test_layout();
    if (failures) { std::printf("%d FAILURES\n", failures); return 1; }
    std::printf("native host test OK\n");
    return 0;
}
