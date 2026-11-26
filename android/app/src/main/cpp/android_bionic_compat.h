#pragma once

// Zero-intrusion compatibility header pre-included when compiling shared
// Desktop Linux `daemon/src/*.cpp` under Android NDK Bionic libc.
#if defined(__ANDROID__)
#include <malloc.h>

#if __ANDROID_API__ < 36
#ifndef M_PURGE
#define M_PURGE -101
#endif

static inline int nexime_bionic_malloc_trim(size_t /*pad*/) {
    // Instruct Android's Scudo / Jemalloc allocator to purge unused dirty pages back to OS
    return mallopt(M_PURGE, 0);
}

#define malloc_trim(pad) nexime_bionic_malloc_trim(pad)
#endif
#endif
