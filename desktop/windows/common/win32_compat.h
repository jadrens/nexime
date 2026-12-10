#pragma once
// Force-included compatibility shim when compiling core/native/*.cpp under MinGW-w64 / MSVC.
#ifdef _WIN32
#include <cstdio>
#include <malloc.h>
#ifndef __GLIBC__
static inline int malloc_trim(size_t /*pad*/) {
    _heapmin();
    return 1;
}
#endif
#endif
