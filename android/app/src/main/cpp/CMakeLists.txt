cmake_minimum_required(VERSION 3.22.1)
project(nexime_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(NEXIME_ENABLE_KLEIDIAI "Enable ARM64 KleidiAI Q4_K_M / IQ4_XS microkernels in llama.cpp" ON)
option(NEXIME_ENABLE_VULKAN "Enable Vulkan mobile GPU backend (Adreno / Mali / Xclipse)" OFF)

# -----------------------------------------------------------------------------
# 1. Locate shared Desktop C++ engine sources (`nexime/core/native/`)
#    From `android/app/src/main/cpp`, repo root is `../../../../..`
#    (also checks `../../../..` if invoked from an alternate layout).
# -----------------------------------------------------------------------------
get_filename_component(NEXIME_CANDIDATE_5 "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
get_filename_component(NEXIME_CANDIDATE_4 "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

if(EXISTS "${NEXIME_CANDIDATE_5}/core/native/llama_engine.hpp")
    set(NEXIME_REPO_ROOT "${NEXIME_CANDIDATE_5}")
elseif(EXISTS "${NEXIME_CANDIDATE_4}/core/native/llama_engine.hpp")
    set(NEXIME_REPO_ROOT "${NEXIME_CANDIDATE_4}")
else()
    message(FATAL_ERROR "Cannot locate shared core/native/llama_engine.hpp from ${CMAKE_CURRENT_SOURCE_DIR}")
endif()

set(NEXIME_DAEMON_SRC_DIR "${NEXIME_REPO_ROOT}/core/native")
message(STATUS "[nexime_jni] Shared daemon C++ sources: ${NEXIME_DAEMON_SRC_DIR}")

# -----------------------------------------------------------------------------
# 2. Discover llama.cpp, SQLite3 (amalgamation or package), and nlohmann_json
# -----------------------------------------------------------------------------
set(LLAMA_CPP_DIR "$ENV{LLAMA_CPP_DIR}" CACHE PATH "Path to llama.cpp source tree")
if(NOT LLAMA_CPP_DIR)
    if(EXISTS "${NEXIME_REPO_ROOT}/third_party/llama.cpp/CMakeLists.txt")
        set(LLAMA_CPP_DIR "${NEXIME_REPO_ROOT}/third_party/llama.cpp")
    elseif(EXISTS "${NEXIME_REPO_ROOT}/../qwen-pinyin-fcitx5/third_party/llama.cpp/CMakeLists.txt")
        get_filename_component(LLAMA_CPP_DIR "${NEXIME_REPO_ROOT}/../qwen-pinyin-fcitx5/third_party/llama.cpp" ABSOLUTE)
    endif()
endif()

set(SQLITE3_AMALGAMATION_DIR "${NEXIME_REPO_ROOT}/third_party/sqlite3" CACHE PATH "Path to sqlite3.c + sqlite3.h amalgamation")
set(NLOHMANN_JSON_INCLUDE_DIR "${NEXIME_REPO_ROOT}/third_party/nlohmann_json/include" CACHE PATH "Path to nlohmann/json.hpp include root")

set(HAS_SQLITE3 FALSE)
if(EXISTS "${SQLITE3_AMALGAMATION_DIR}/sqlite3.c" AND EXISTS "${SQLITE3_AMALGAMATION_DIR}/sqlite3.h")
    add_library(nexime_sqlite3 STATIC "${SQLITE3_AMALGAMATION_DIR}/sqlite3.c")
    target_include_directories(nexime_sqlite3 PUBLIC "${SQLITE3_AMALGAMATION_DIR}")
    target_compile_definitions(nexime_sqlite3 PRIVATE
        SQLITE_THREADSAFE=2
        SQLITE_DEFAULT_MEMSTATUS=0
        SQLITE_OMIT_LOAD_EXTENSION=1
    )
    set(NEXIME_SQLITE_TARGET nexime_sqlite3)
    set(HAS_SQLITE3 TRUE)
elseif(NOT ANDROID)
    find_package(SQLite3 QUIET)
    if(SQLite3_FOUND)
        if(TARGET SQLite3::SQLite3)
            set(NEXIME_SQLITE_TARGET SQLite3::SQLite3)
        else()
            set(NEXIME_SQLITE_TARGET SQLite::SQLite3)
        endif()
        set(HAS_SQLITE3 TRUE)
    endif()
endif()

set(HAS_NLOHMANN_JSON FALSE)
if(EXISTS "${NLOHMANN_JSON_INCLUDE_DIR}/nlohmann/json.hpp")
    add_library(nexime_nlohmann_json INTERFACE)
    target_include_directories(nexime_nlohmann_json INTERFACE "${NLOHMANN_JSON_INCLUDE_DIR}")
    set(NEXIME_JSON_TARGET nexime_nlohmann_json)
    set(HAS_NLOHMANN_JSON TRUE)
elseif(NOT ANDROID)
    find_package(nlohmann_json QUIET)
    if(nlohmann_json_FOUND)
        set(NEXIME_JSON_TARGET nlohmann_json::nlohmann_json)
        set(HAS_NLOHMANN_JSON TRUE)
    endif()
endif()

set(HAS_LLAMA_CPP FALSE)
if(LLAMA_CPP_DIR AND EXISTS "${LLAMA_CPP_DIR}/include/llama.h")
    set(HAS_LLAMA_CPP TRUE)
endif()

# -----------------------------------------------------------------------------
# 3. Configure portable ARM64 baseline + runtime-dispatched KleidiAI / Vulkan
#    Never hardcode +dotprod/+fp16 globally: Snapdragon 845 and older arm64-v8a
#    SoCs lack asimddp and will SIGILL inside ggml_graph_compute. KleidiAI still
#    dispatches dotprod/i8mm/sme microkernels at runtime when hardware supports them.
# -----------------------------------------------------------------------------
if(ANDROID AND CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
endif()

if(HAS_LLAMA_CPP AND HAS_SQLITE3 AND HAS_NLOHMANN_JSON)
    message(STATUS "[nexime_jni] Full Qwen3-0.6B + SQLite C++ engine enabled (llama.cpp=${LLAMA_CPP_DIR})")

    if(NOT TARGET llama)
        if(ANDROID)
            # Disable OpenMP on Android big.LITTLE CPUs to avoid spinlock thermal throttling
            set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
            set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
            set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
            set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
            set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
            set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

            if(CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a" AND NEXIME_ENABLE_KLEIDIAI)
                set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
            endif()

            if(NEXIME_ENABLE_VULKAN)
                set(GGML_VULKAN ON CACHE BOOL "" FORCE)
            endif()
            add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama_cpp_build" EXCLUDE_FROM_ALL)
        elseif(EXISTS "${LLAMA_CPP_DIR}/build/bin/libllama.so")
            set(NEXIME_PREBUILT_LLAMA_DIR "${LLAMA_CPP_DIR}/build/bin")
        else()
            add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama_cpp_build" EXCLUDE_FROM_ALL)
        endif()
    endif()

    add_library(nexime_jni SHARED
        nexime_jni.cpp
        "${NEXIME_DAEMON_SRC_DIR}/pinyin_segment.cpp"
        "${NEXIME_DAEMON_SRC_DIR}/lexicon_db.cpp"
        "${NEXIME_DAEMON_SRC_DIR}/lexicon_db_fuzzy.cpp"
        "${NEXIME_DAEMON_SRC_DIR}/llama_engine.cpp"
        "${NEXIME_DAEMON_SRC_DIR}/llama_engine_decode.cpp"
    )

    target_compile_definitions(nexime_jni PRIVATE
        NEXIME_JNI_FULL_ENGINE=1
        LLAMA_BACKEND_DIR=""
    )

    target_compile_options(nexime_jni PRIVATE
        -include "${CMAKE_CURRENT_SOURCE_DIR}/android_bionic_compat.h"
    )

    target_include_directories(nexime_jni PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
        "${NEXIME_DAEMON_SRC_DIR}"
        "${LLAMA_CPP_DIR}/include"
        "${LLAMA_CPP_DIR}/ggml/include"
    )

    if(DEFINED NEXIME_PREBUILT_LLAMA_DIR)
        target_link_directories(nexime_jni PRIVATE "${NEXIME_PREBUILT_LLAMA_DIR}")
        target_link_libraries(nexime_jni PRIVATE
            llama
            ggml
            ggml-base
            ${NEXIME_SQLITE_TARGET}
            ${NEXIME_JSON_TARGET}
        )
    else()
        target_link_libraries(nexime_jni PRIVATE
            llama
            ggml
            ${NEXIME_SQLITE_TARGET}
            ${NEXIME_JSON_TARGET}
        )
    endif()
else()
    message(STATUS "[nexime_jni] Building JNI + shared pinyin_segment.cpp in lightweight mode "
        "(HAS_LLAMA_CPP=${HAS_LLAMA_CPP}, HAS_SQLITE3=${HAS_SQLITE3}, HAS_NLOHMANN_JSON=${HAS_NLOHMANN_JSON}). "
        "Vendor third_party/{sqlite3,nlohmann_json,llama.cpp} to activate NEXIME_JNI_FULL_ENGINE=1.")

    add_library(nexime_jni SHARED
        nexime_jni.cpp
        "${NEXIME_DAEMON_SRC_DIR}/pinyin_segment.cpp"
    )

    target_compile_definitions(nexime_jni PRIVATE
        NEXIME_JNI_FULL_ENGINE=0
    )

    target_include_directories(nexime_jni PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
        "${NEXIME_DAEMON_SRC_DIR}"
    )
endif()

if(ANDROID)
    find_library(ANDROID_LOG_LIB log REQUIRED)
    target_link_libraries(nexime_jni PRIVATE ${ANDROID_LOG_LIB})
    if(NEXIME_ENABLE_VULKAN)
        find_library(ANDROID_VULKAN_LIB vulkan)
        if(ANDROID_VULKAN_LIB)
            target_link_libraries(nexime_jni PRIVATE ${ANDROID_VULKAN_LIB})
        endif()
    endif()
else()
    find_package(JNI REQUIRED)
    find_package(Threads REQUIRED)
    target_include_directories(nexime_jni PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(nexime_jni PRIVATE Threads::Threads)
endif()
