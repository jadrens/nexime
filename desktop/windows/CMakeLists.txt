cmake_minimum_required(VERSION 3.20)
project(nexime_windows LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

if(CMAKE_SIZEOF_VOID_P EQUAL 8)
    set(NEXIME_IS_64BIT ON)
else()
    set(NEXIME_IS_64BIT OFF)
endif()

if(WIN32 AND NEXIME_IS_64BIT)
    set(NEXIME_DEFAULT_SERVER ON)
    set(NEXIME_DEFAULT_LLAMA ON)
else()
    set(NEXIME_DEFAULT_SERVER OFF)
    set(NEXIME_DEFAULT_LLAMA OFF)
endif()

if(WIN32)
    set(NEXIME_DEFAULT_TSF ON)
    set(NEXIME_DEFAULT_TESTS OFF)
else()
    set(NEXIME_DEFAULT_TSF OFF)
    set(NEXIME_DEFAULT_TESTS ON)
endif()

option(NEXIME_BUILD_SERVER "Build NeximeServer.exe (engine + Direct2D candidate window + tray + Named Pipe IPC)" ${NEXIME_DEFAULT_SERVER})
option(NEXIME_BUILD_TSF    "Build NeximeTSF.dll / NeximeTSF32.dll (Windows TSF COM Text Input Processor)" ${NEXIME_DEFAULT_TSF})
option(NEXIME_WITH_LLAMA   "Build embedded Qwen3-0.6B neural refinement via llama.cpp" ${NEXIME_DEFAULT_LLAMA})
option(NEXIME_BUILD_TESTS  "Build unit test executables" ${NEXIME_DEFAULT_TESTS})

get_filename_component(NEXIME_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../.." ABSOLUTE)
set(NEXIME_DAEMON_SRC_DIR "${NEXIME_REPO_ROOT}/core/native")
set(NEXIME_SQLITE3_DIR    "${NEXIME_REPO_ROOT}/third_party/sqlite3")
set(NEXIME_JSON_INC_DIR   "${NEXIME_REPO_ROOT}/third_party/nlohmann_json/include")
set(NEXIME_LLAMA_DIR      "${NEXIME_REPO_ROOT}/third_party/llama.cpp" CACHE PATH "Path to llama.cpp source tree")

find_package(Threads REQUIRED)

# -----------------------------------------------------------------------------
# Header-only nlohmann::json
# -----------------------------------------------------------------------------
add_library(nexime_nlohmann_json INTERFACE)
target_include_directories(nexime_nlohmann_json INTERFACE "${NEXIME_JSON_INC_DIR}")

# -----------------------------------------------------------------------------
# Static SQLite3 amalgamation & Nexime Engine (Server / Tests)
# -----------------------------------------------------------------------------
if(NEXIME_BUILD_SERVER OR NEXIME_BUILD_TESTS)
    add_library(nexime_sqlite3 STATIC
        "${NEXIME_SQLITE3_DIR}/sqlite3.c"
    )
    target_include_directories(nexime_sqlite3 PUBLIC "${NEXIME_SQLITE3_DIR}")
    target_compile_definitions(nexime_sqlite3 PRIVATE
        SQLITE_THREADSAFE=2
        SQLITE_DEFAULT_MEMSTATUS=0
        SQLITE_OMIT_LOAD_EXTENSION=1
    )
    if(NOT MSVC)
        target_compile_options(nexime_sqlite3 PRIVATE -w)
    endif()

    set(NEXIME_LLAMA_ENABLED OFF)
    if(NEXIME_WITH_LLAMA AND EXISTS "${NEXIME_LLAMA_DIR}/CMakeLists.txt")
        set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
        set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
        set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
        set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
        set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
        set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
        set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
        set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)

        if(WIN32 AND CMAKE_CROSSCOMPILING AND NEXIME_IS_64BIT)
            # Portable Haswell AVX2 static CPU configuration for Windows x64
            set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
            set(GGML_AVX ON CACHE BOOL "" FORCE)
            set(GGML_AVX2 ON CACHE BOOL "" FORCE)
            set(GGML_FMA ON CACHE BOOL "" FORCE)
            set(GGML_F16C ON CACHE BOOL "" FORCE)
            set(GGML_BMI2 ON CACHE BOOL "" FORCE)
            set(GGML_AVX512 OFF CACHE BOOL "" FORCE)
            set(GGML_AVX512_VBMI OFF CACHE BOOL "" FORCE)
            set(GGML_AVX512_VNNI OFF CACHE BOOL "" FORCE)
            set(GGML_AVX512_BF16 OFF CACHE BOOL "" FORCE)
        endif()

        add_subdirectory("${NEXIME_LLAMA_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama_cpp" EXCLUDE_FROM_ALL)

        add_library(nexime_llama_core STATIC
            "${NEXIME_DAEMON_SRC_DIR}/pinyin_segment.cpp"
            "${NEXIME_DAEMON_SRC_DIR}/lexicon_db.cpp"
            "${NEXIME_DAEMON_SRC_DIR}/lexicon_db_fuzzy.cpp"
            "${NEXIME_DAEMON_SRC_DIR}/llama_engine.cpp"
            "${NEXIME_DAEMON_SRC_DIR}/llama_engine_decode.cpp"
        )
        target_include_directories(nexime_llama_core PUBLIC
            "${NEXIME_DAEMON_SRC_DIR}"
            "${NEXIME_LLAMA_DIR}/include"
            "${NEXIME_LLAMA_DIR}/ggml/include"
        )
        if(WIN32)
            target_compile_options(nexime_llama_core PRIVATE
                -include "${CMAKE_CURRENT_SOURCE_DIR}/common/win32_compat.h"
            )
            target_compile_definitions(nexime_llama_core PRIVATE
                WIN32_LEAN_AND_MEAN
                NOMINMAX
            )
        endif()
        target_link_libraries(nexime_llama_core PUBLIC
            llama
            ggml
            ggml-base
            nexime_sqlite3
            nexime_nlohmann_json
            Threads::Threads
        )
        set(NEXIME_LLAMA_ENABLED ON)
    endif()

    add_library(nexime_engine STATIC
        engine/chinese_script.cpp
        engine/cloud_pinyin.cpp
        engine/config.cpp
        engine/schemas.cpp
        engine/user_dict.cpp
        engine/lexicon_phase0.cpp
        engine/lexicon_phase0_queries.cpp
        engine/llm_next_suggest.cpp
        engine/llm_next_prompt.cpp
        engine/plugin_manager.cpp
        engine/plugin_parser.cpp
        engine/pipeline.cpp
        engine/pipeline_modes.cpp
        engine/pipeline_candidates.cpp
    )
    target_include_directories(nexime_engine PUBLIC
        "${CMAKE_CURRENT_SOURCE_DIR}"
    )
    target_link_libraries(nexime_engine PUBLIC
        nexime_sqlite3
        nexime_nlohmann_json
        Threads::Threads
    )
    if(WIN32)
        target_compile_definitions(nexime_engine PUBLIC
            UNICODE
            _UNICODE
            WIN32_LEAN_AND_MEAN
            NOMINMAX
        )
        target_link_libraries(nexime_engine PUBLIC winhttp)
    endif()
    if(NEXIME_LLAMA_ENABLED)
        target_compile_definitions(nexime_engine PUBLIC NEXIME_WITH_LLAMA=1)
        target_link_libraries(nexime_engine PUBLIC nexime_llama_core)
    endif()
endif()

# -----------------------------------------------------------------------------
# NeximeServer.exe (Windows x64 user-session daemon + Direct2D candidate popup)
# -----------------------------------------------------------------------------
if(WIN32 AND NEXIME_BUILD_SERVER)
    add_executable(NeximeServer
        server/pipe_server.cpp
        server/settings_http_server.cpp
        server/candidate_window.cpp
        server/tray_icon.cpp
        server/main.cpp
        server/app.rc
    )
    set_target_properties(NeximeServer PROPERTIES
        OUTPUT_NAME "NeximeServer"
    )
    target_include_directories(NeximeServer PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
    )
    target_compile_definitions(NeximeServer PRIVATE
        UNICODE
        _UNICODE
        WIN32_LEAN_AND_MEAN
        NOMINMAX
    )
    target_link_libraries(NeximeServer PRIVATE
        nexime_engine
    )
    if(MINGW)
        target_compile_options(NeximeServer PRIVATE
            -ffunction-sections
            -fdata-sections
        )
        target_link_options(NeximeServer PRIVATE
            -mwindows
            -static-libgcc
            -static-libstdc++
            -Wl,--gc-sections
            $<$<CONFIG:Release>:-s>
        )
        target_link_libraries(NeximeServer PRIVATE
            -Wl,-Bstatic,--whole-archive winpthread -Wl,--no-whole-archive,-Bdynamic
            ws2_32
            d2d1
            dwrite
            dwmapi
            ole32
            shell32
            advapi32
            user32
            gdi32
            shcore
            uuid
        )
    else()
        target_link_libraries(NeximeServer PRIVATE
            ws2_32
            d2d1
            dwrite
            dwmapi
            ole32
            shell32
            advapi32
            user32
            gdi32
            shcore
            uuid
        )
    endif()
endif()

# -----------------------------------------------------------------------------
# NeximeTSF.dll (x64) / NeximeTSF32.dll (x86 WOW64) COM Text Input Processor
# -----------------------------------------------------------------------------
if(WIN32 AND NEXIME_BUILD_TSF)
    if(NEXIME_IS_64BIT)
        set(NEXIME_TSF_OUTPUT_NAME "NeximeTSF")
    else()
        set(NEXIME_TSF_OUTPUT_NAME "NeximeTSF32")
    endif()

    add_library(NeximeTSF SHARED
        tsf/key_mapper.cpp
        tsf/ipc_client.cpp
        tsf/edit_session.cpp
        tsf/text_service.cpp
        tsf/text_service_keys.cpp
        tsf/dllmain.cpp
        tsf/NeximeTSF.def
    )
    set_target_properties(NeximeTSF PROPERTIES
        PREFIX ""
        OUTPUT_NAME "${NEXIME_TSF_OUTPUT_NAME}"
    )
    target_include_directories(NeximeTSF PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
    )
    target_compile_definitions(NeximeTSF PRIVATE
        UNICODE
        _UNICODE
        WIN32_LEAN_AND_MEAN
        NOMINMAX
    )
    target_link_libraries(NeximeTSF PRIVATE
        nexime_nlohmann_json
    )
    if(MINGW)
        target_compile_options(NeximeTSF PRIVATE
            -ffunction-sections
            -fdata-sections
        )
        target_link_options(NeximeTSF PRIVATE
            -static-libgcc
            -static-libstdc++
            -Wl,--gc-sections
            $<$<CONFIG:Release>:-s>
        )
        if(NOT NEXIME_IS_64BIT)
            target_link_options(NeximeTSF PRIVATE
                -Wl,--kill-at
                -Wl,--enable-stdcall-fixup
            )
        endif()
        target_link_libraries(NeximeTSF PRIVATE
            -Wl,-Bstatic,--whole-archive winpthread -Wl,--no-whole-archive,-Bdynamic
            ole32
            oleaut32
            uuid
            advapi32
            user32
            gdi32
        )
    else()
        target_link_libraries(NeximeTSF PRIVATE
            ole32
            oleaut32
            uuid
            advapi32
            user32
            gdi32
        )
    endif()
endif()

# -----------------------------------------------------------------------------
# Unit Tests (native Linux host or Windows)
# -----------------------------------------------------------------------------
if(NEXIME_BUILD_TESTS)
    enable_testing()

    if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/test_schemas.cpp")
        add_executable(test_windows_schemas tests/test_schemas.cpp)
        target_link_libraries(test_windows_schemas PRIVATE nexime_engine)
        add_test(NAME test_windows_schemas COMMAND test_windows_schemas)
    endif()

    if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/test_pipeline.cpp")
        add_executable(test_windows_pipeline tests/test_pipeline.cpp)
        target_link_libraries(test_windows_pipeline PRIVATE nexime_engine)
        add_test(NAME test_windows_pipeline COMMAND test_windows_pipeline)
    endif()

    if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/test_llm_next_suggest.cpp")
        add_executable(test_windows_llm_next_suggest tests/test_llm_next_suggest.cpp)
        target_link_libraries(test_windows_llm_next_suggest PRIVATE nexime_engine)
        add_test(NAME test_windows_llm_next_suggest COMMAND test_windows_llm_next_suggest)
    endif()

    if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/test_plugins_and_settings.cpp")
        add_executable(test_windows_plugins
            tests/test_plugins_and_settings.cpp
            server/settings_http_server.cpp
        )
        target_link_libraries(test_windows_plugins PRIVATE nexime_engine)
        if(WIN32)
            target_link_libraries(test_windows_plugins PRIVATE ws2_32)
        endif()
        add_test(NAME test_windows_plugins COMMAND test_windows_plugins)
    endif()
endif()
