#include "arm64_hook.hpp"

#include <android/log.h>
#include <sys/mman.h>
#include <unistd.h>
#include <cstring>
#include <mutex>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AstroDXPlugin", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AstroDXPlugin", __VA_ARGS__)

namespace adx_hook {

namespace {

std::mutex g_tramp_mutex;
uint8_t* g_tramp_page = nullptr;
size_t g_tramp_used = 0;
constexpr size_t kTrampPageSize = 65536;

void* AllocTrampoline(size_t bytes) {
    std::lock_guard<std::mutex> lk(g_tramp_mutex);
    bytes = (bytes + 15u) & ~15u;
    if (!g_tramp_page || g_tramp_used + bytes > kTrampPageSize) {
        void* p = mmap(nullptr, kTrampPageSize, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) {
            return nullptr;
        }
        g_tramp_page = reinterpret_cast<uint8_t*>(p);
        g_tramp_used = 0;
    }
    void* res = g_tramp_page + g_tramp_used;
    g_tramp_used += bytes;
    return res;
}

bool MakeWritableExec(void* addr, size_t len) {
    long page_size = sysconf(_SC_PAGESIZE);
    uintptr_t start = reinterpret_cast<uintptr_t>(addr) & ~static_cast<uintptr_t>(page_size - 1);
    uintptr_t end = (reinterpret_cast<uintptr_t>(addr) + len + page_size - 1) &
                    ~static_cast<uintptr_t>(page_size - 1);
    if (mprotect(reinterpret_cast<void*>(start), end - start, PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
        return true;
    }
    LOGE("mprotect(RWX) failed at %p", addr);
    return false;
}

int64_t SignExtend(uint64_t val, int bits) {
    uint64_t mask = 1ULL << (bits - 1);
    return static_cast<int64_t>((val ^ mask) - mask);
}

void EmitU32(uint32_t*& out, uint32_t v) {
    *out++ = v;
}

void EmitU64(uint32_t*& out, uint64_t v) {
    std::memcpy(out, &v, sizeof(v));
    out += 2;
}

// Emits: MOVZ Xreg, #lo; MOVK Xreg, #m1, lsl 16; MOVK Xreg, #m2, lsl 32; MOVK Xreg, #hi, lsl 48
void EmitLoadImm64(uint32_t*& out, uint32_t reg, uint64_t imm) {
    reg &= 31u;
    EmitU32(out, 0xD2800000u | (static_cast<uint32_t>((imm >> 0) & 0xFFFFu) << 5) | reg);
    EmitU32(out, 0xF2A00000u | (static_cast<uint32_t>((imm >> 16) & 0xFFFFu) << 5) | reg);
    EmitU32(out, 0xF2C00000u | (static_cast<uint32_t>((imm >> 32) & 0xFFFFu) << 5) | reg);
    EmitU32(out, 0xF2E00000u | (static_cast<uint32_t>((imm >> 48) & 0xFFFFu) << 5) | reg);
}

// Emits 16-byte absolute branch: LDR X16, #8; BR X16; .quad target
void EmitAbsJumpX16(uint32_t*& out, uint64_t dst) {
    EmitU32(out, 0x58000050u); // LDR X16, #8
    EmitU32(out, 0xD61F0200u); // BR X16
    EmitU64(out, dst);
}

// Relocates a single ARM64 instruction originally at `pc` into `out`.
void RelocateInsn(uint32_t insn, uint64_t pc, uint32_t*& out) {
    // 1. ADRP Xd, imm  ((insn & 0x9F000000) == 0x90000000)
    if ((insn & 0x9F000000u) == 0x90000000u) {
        uint32_t rd = insn & 0x1Fu;
        uint64_t immlo = (insn >> 29) & 0x3u;
        uint64_t immhi = (insn >> 5) & 0x7FFFFu;
        int64_t offset = SignExtend((immhi << 2) | immlo, 21) << 12;
        uint64_t target_page = (pc & ~0xFFFULL) + static_cast<uint64_t>(offset);
        EmitLoadImm64(out, rd, target_page);
        return;
    }

    // 2. ADR Xd, imm ((insn & 0x9F000000) == 0x10000000)
    if ((insn & 0x9F000000u) == 0x10000000u) {
        uint32_t rd = insn & 0x1Fu;
        uint64_t immlo = (insn >> 29) & 0x3u;
        uint64_t immhi = (insn >> 5) & 0x7FFFFu;
        int64_t offset = SignExtend((immhi << 2) | immlo, 21);
        uint64_t target_addr = pc + static_cast<uint64_t>(offset);
        EmitLoadImm64(out, rd, target_addr);
        return;
    }

    // 3. B / BL ((insn & 0x7C000000) == 0x14000000)
    if ((insn & 0x7C000000u) == 0x14000000u) {
        bool is_bl = (insn & 0x80000000u) != 0;
        int64_t offset = SignExtend(insn & 0x03FFFFFFu, 26) << 2;
        uint64_t target_addr = pc + static_cast<uint64_t>(offset);
        EmitLoadImm64(out, 17, target_addr);
        EmitU32(out, is_bl ? 0xD63F0220u : 0xD61F0220u); // BLR X17 / BR X17
        return;
    }

    // 4. CBZ / CBNZ ((insn & 0x7E000000) == 0x34000000)
    if ((insn & 0x7E000000u) == 0x34000000u) {
        int64_t offset = SignExtend((insn >> 5) & 0x7FFFFu, 19) << 2;
        uint64_t target_addr = pc + static_cast<uint64_t>(offset);
        // Invert bit 24 (CBZ <-> CBNZ) and branch over the 5-instruction (20-byte) jump if NOT taken
        uint32_t inverted = (insn ^ 0x01000000u) & ~0x00FFFFE0u;
        inverted |= (6u << 5); // skip next 5 insns (pc + 24 bytes)
        EmitU32(out, inverted);
        EmitLoadImm64(out, 17, target_addr);
        EmitU32(out, 0xD61F0220u); // BR X17
        return;
    }

    // 5. TBZ / TBNZ ((insn & 0x7E000000) == 0x36000000)
    if ((insn & 0x7E000000u) == 0x36000000u) {
        int64_t offset = SignExtend((insn >> 5) & 0x3FFFu, 14) << 2;
        uint64_t target_addr = pc + static_cast<uint64_t>(offset);
        uint32_t inverted = (insn ^ 0x01000000u) & ~0x0007FFE0u;
        inverted |= (6u << 5); // skip next 5 insns
        EmitU32(out, inverted);
        EmitLoadImm64(out, 17, target_addr);
        EmitU32(out, 0xD61F0220u); // BR X17
        return;
    }

    // 6. B.cond ((insn & 0xFF000010) == 0x54000000)
    if ((insn & 0xFF000010u) == 0x54000000u) {
        int64_t offset = SignExtend((insn >> 5) & 0x7FFFFu, 19) << 2;
        uint64_t target_addr = pc + static_cast<uint64_t>(offset);
        uint32_t inverted = (insn ^ 0x00000001u) & ~0x00FFFFE0u;
        inverted |= (6u << 5);
        EmitU32(out, inverted);
        EmitLoadImm64(out, 17, target_addr);
        EmitU32(out, 0xD61F0220u); // BR X17
        return;
    }

    // 7. LDR Wt / Xt / LDRSW Xt (literal) ((insn & 0x3B000000) == 0x18000000)
    if ((insn & 0x3B000000u) == 0x18000000u) {
        uint32_t rt = insn & 0x1Fu;
        uint32_t opc = (insn >> 30) & 0x3u;
        int64_t offset = SignExtend((insn >> 5) & 0x7FFFFu, 19) << 2;
        uint64_t lit_addr = pc + static_cast<uint64_t>(offset);
        EmitLoadImm64(out, 17, lit_addr);
        if (opc == 0) {
            EmitU32(out, 0xB9400220u | rt); // LDR Wt, [X17]
        } else if (opc == 1) {
            EmitU32(out, 0xF9400220u | rt); // LDR Xt, [X17]
        } else if (opc == 2) {
            EmitU32(out, 0xB9800220u | rt); // LDRSW Xt, [X17]
        } else {
            EmitU32(out, insn);
        }
        return;
    }

    // Default: position-independent instruction, copy verbatim
    EmitU32(out, insn);
}

} // namespace

bool InstallInlineHook(void* target, void* replacement, void** out_original) {
    if (!target || !replacement) {
        return false;
    }
    auto* code = reinterpret_cast<uint32_t*>(target);
    uint64_t base_pc = reinterpret_cast<uint64_t>(target);

    if (out_original) {
        void* tramp_mem = AllocTrampoline(256);
        if (!tramp_mem) {
            LOGE("AllocTrampoline failed");
            return false;
        }
        auto* out = reinterpret_cast<uint32_t*>(tramp_mem);
        for (int i = 0; i < 4; ++i) {
            RelocateInsn(code[i], base_pc + static_cast<uint64_t>(i * 4), out);
        }
        EmitAbsJumpX16(out, base_pc + 16ULL);
        __builtin___clear_cache(reinterpret_cast<char*>(tramp_mem), reinterpret_cast<char*>(out));
        *out_original = tramp_mem;
    }

    if (!MakeWritableExec(target, 16)) {
        return false;
    }
    uint32_t patch[4];
    uint32_t* p = patch;
    EmitAbsJumpX16(p, reinterpret_cast<uint64_t>(replacement));
    std::memcpy(target, patch, sizeof(patch));
    __builtin___clear_cache(reinterpret_cast<char*>(target), reinterpret_cast<char*>(target) + 16);
    LOGI("Inline hook installed: %p -> %p (orig=%p)", target, replacement, out_original ? *out_original : nullptr);
    return true;
}

bool PatchReturnTrue(void* target) {
    if (!target || !MakeWritableExec(target, 8)) {
        return false;
    }
    auto* code = reinterpret_cast<uint32_t*>(target);
    code[0] = 0x52800020u; // MOV W0, #1
    code[1] = 0xD65F03C0u; // RET
    __builtin___clear_cache(reinterpret_cast<char*>(target), reinterpret_cast<char*>(target) + 8);
    LOGI("Patched ReturnTrue at %p", target);
    return true;
}

bool PatchU32(void* target, uint32_t insn) {
    if (!target || !MakeWritableExec(target, 4)) {
        return false;
    }
    *reinterpret_cast<uint32_t*>(target) = insn;
    __builtin___clear_cache(reinterpret_cast<char*>(target), reinterpret_cast<char*>(target) + 4);
    return true;
}

} // namespace adx_hook
