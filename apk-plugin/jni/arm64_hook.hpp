#pragma once

#include <cstdint>

namespace adx_hook {

// Installs an ARM64 inline hook at `target` redirecting to `replacement`.
// If `out_original` is non-null, builds an executable trampoline relocating the overwritten
// 16 bytes (including PC-relative ADRP/ADR/B/BL/CBZ/CBNZ/TBZ/TBNZ/B.cond/LDR literal)
// so calling `*out_original` invokes the original function cleanly.
bool InstallInlineHook(void* target, void* replacement, void** out_original);

// Replaces a zero-arg boolean function with `mov w0, #1; ret` (8 bytes).
bool PatchReturnTrue(void* target);

// Patches a single 32-bit ARM64 instruction word at `target` and flushes I-cache.
bool PatchU32(void* target, uint32_t insn);

} // namespace adx_hook
