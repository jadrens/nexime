#pragma once

// Zero-intrusion compatibility header pre-included when compiling shared
// Desktop Linux `core/native/*.cpp` under Android NDK Bionic libc.
#if defined(__ANDROID__)
#include <stddef.h>
#include <malloc.h>

#ifndef malloc_trim
#ifndef M_PURGE
#define M_PURGE -101
#endif

static inline int nexime_bionic_malloc_trim(size_t /*pad*/) {
#if defined(__ANDROID_API__) && __ANDROID_API__ >= 26
    // Instruct Android's Scudo / Jemalloc allocator to purge unused dirty pages back to OS
    return mallopt(M_PURGE, 0);
#else
    return 0;
#endif
}

#define malloc_trim(pad) nexime_bionic_malloc_trim(pad)
#endif
#endif
