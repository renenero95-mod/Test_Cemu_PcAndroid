#include "c2a_runtime.h"

#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

namespace c2a {
namespace {

thread_local const Context* tl_ctx = nullptr;

inline uint64_t ea(const Context& c, uint64_t a) { return c.addr32 ? (a & 0xFFFFFFFFull) : a; }

// Region lookup without signed overflow: the access [addr, addr+len) must lie inside the region. (The first version of GuestMemory.kt compared `addr + len <= end` in
// signed arithmetic, which wraps for addresses within `len` of 2^63 and then indexed far outside the region; both implementations now use this unsigned form.)
const Region* find(const Context& c, int64_t addr, int len) {
    for (size_t i = 0; i < c.count; i++) {
        const Region& r = c.regions[i];
        const uint64_t off = static_cast<uint64_t>(addr) - static_cast<uint64_t>(r.base);
        const uint64_t size = static_cast<uint64_t>(r.size);
        if (static_cast<uint64_t>(len) <= size && off <= size - static_cast<uint64_t>(len)) return &r;
    }
    return nullptr;
}

inline R fault(const Context& c, uint64_t code, uint64_t addr) {
    std::memcpy(c.state + kFaultAddr, &addr, 8);  // little endian host (Android ARM64 / x86-64)
    return R{0, code};
}

}  // namespace

R guest_load(const Context& c, uint64_t a, int bytes) {
    const uint64_t addr = ea(c, a);
    if (addr & static_cast<uint64_t>(bytes - 1)) return fault(c, kUnaligned, addr);
    const Region* r = find(c, static_cast<int64_t>(addr), bytes);
    if (!r) return fault(c, kUnmappedRead, addr);
    const uint8_t* p = r->data + (static_cast<int64_t>(addr) - r->base);
    uint64_t v = 0;
    for (int k = 0; k < bytes; k++) v = (v << 8) | p[k];
    return R{v, kNoFault};
}

R guest_store(const Context& c, uint64_t a, uint64_t value, int bytes) {
    const uint64_t addr = ea(c, a);
    if (addr & static_cast<uint64_t>(bytes - 1)) return fault(c, kUnaligned, addr);
    const Region* r = find(c, static_cast<int64_t>(addr), bytes);
    if (!r) return fault(c, kUnmappedWrite, addr);
    if (!r->writable) return fault(c, kWriteToReadOnly, addr);
    uint8_t* p = r->data + (static_cast<int64_t>(addr) - r->base);
    for (int k = 0; k < bytes; k++) p[k] = static_cast<uint8_t>(value >> (8 * (bytes - 1 - k)));
    return R{0, kNoFault};
}

extern "C" {
R c2a_load1(uint64_t a) { return guest_load(*tl_ctx, a, 1); }
R c2a_load2(uint64_t a) { return guest_load(*tl_ctx, a, 2); }
R c2a_load4(uint64_t a) { return guest_load(*tl_ctx, a, 4); }
R c2a_load8(uint64_t a) { return guest_load(*tl_ctx, a, 8); }
R c2a_store1(uint64_t a, uint64_t v) { return guest_store(*tl_ctx, a, v, 1); }
R c2a_store2(uint64_t a, uint64_t v) { return guest_store(*tl_ctx, a, v, 2); }
R c2a_store4(uint64_t a, uint64_t v) { return guest_store(*tl_ctx, a, v, 4); }
R c2a_store8(uint64_t a, uint64_t v) { return guest_store(*tl_ctx, a, v, 8); }
}

const HelperTable* helper_table() {
    static const HelperTable table = {{
        reinterpret_cast<void*>(&c2a_load1), reinterpret_cast<void*>(&c2a_load2), reinterpret_cast<void*>(&c2a_load4), reinterpret_cast<void*>(&c2a_load8),
        reinterpret_cast<void*>(&c2a_store1), reinterpret_cast<void*>(&c2a_store2), reinterpret_cast<void*>(&c2a_store4), reinterpret_cast<void*>(&c2a_store8),
    }};
    return &table;
}

uint64_t run_segment(SegmentFn fn, const Context& ctx) {
    const Context* prev = tl_ctx;
    tl_ctx = &ctx;
    const uint64_t status = fn(ctx.state, helper_table());
    tl_ctx = prev;
    return status;
}

CodeBuffer::~CodeBuffer() {
    if (mem_) munmap(mem_, map_size_);
}

const char* CodeBuffer::load(const uint8_t* code, size_t size) {
    if (mem_) return "already loaded";
    if (size == 0) return "empty code";
    const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    const size_t len = (size + page - 1) / page * page;
    void* m = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) return "mmap(RW) failed";
    std::memcpy(m, code, size);
    __builtin___clear_cache(static_cast<char*>(m), static_cast<char*>(m) + size);
    if (mprotect(m, len, PROT_READ | PROT_EXEC) != 0) {
        munmap(m, len);
        return "mprotect(RX) refused (executable anonymous memory not allowed)";
    }
    mem_ = m; map_size_ = len; size_ = size;
    return nullptr;
}

SegmentFn CodeBuffer::entry(size_t offset) const {
    if (!mem_ || offset >= size_ || (offset & 3)) return nullptr;
    return reinterpret_cast<SegmentFn>(static_cast<uint8_t*>(mem_) + offset);
}

}  // namespace c2a
