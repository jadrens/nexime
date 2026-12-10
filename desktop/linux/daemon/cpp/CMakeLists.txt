cmake_minimum_required(VERSION 3.20)
project(qwen_pinyin_daemon LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

option(NEXIME_DAEMON_BUILD_ENGINE "Build llama.cpp Qwen3 inference daemon executable" ON)
set(LLAMA_CPP_DIR "$ENV{LLAMA_CPP_DIR}" CACHE PATH "Path to llama.cpp directory (source + build)")
get_filename_component(NEXIME_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

if(NOT LLAMA_CPP_DIR)
    if(EXISTS "${NEXIME_REPO_ROOT}/third_party/llama.cpp/include/llama.h")
        set(LLAMA_CPP_DIR "${NEXIME_REPO_ROOT}/third_party/llama.cpp")
    elseif(EXISTS "${NEXIME_REPO_ROOT}/../qwen-pinyin-fcitx5/third_party/llama.cpp/include/llama.h")
        set(LLAMA_CPP_DIR "${NEXIME_REPO_ROOT}/../qwen-pinyin-fcitx5/third_party/llama.cpp")
    endif()
endif()

find_package(Threads REQUIRED)
find_package(SQLite3 REQUIRED)
find_package(nlohmann_json REQUIRED)

set(NEXIME_NATIVE_DIR "${NEXIME_REPO_ROOT}/core/native")

add_library(qwen_pinyin_core STATIC
    "${NEXIME_NATIVE_DIR}/pinyin_segment.cpp"
    "${NEXIME_NATIVE_DIR}/lexicon_db.cpp"
    "${NEXIME_NATIVE_DIR}/lexicon_db_fuzzy.cpp"
)
target_include_directories(qwen_pinyin_core PUBLIC
    "${NEXIME_NATIVE_DIR}"
)
if(TARGET SQLite3::SQLite3)
    set(NEXIME_SQLITE_TARGET SQLite3::SQLite3)
else()
    set(NEXIME_SQLITE_TARGET SQLite::SQLite3)
endif()

target_link_libraries(qwen_pinyin_core PUBLIC
    ${NEXIME_SQLITE_TARGET}
    nlohmann_json::nlohmann_json
)

if(NEXIME_DAEMON_BUILD_ENGINE)
    add_executable(qwen-pinyin-daemon
        "${NEXIME_NATIVE_DIR}/llama_engine.cpp"
        "${NEXIME_NATIVE_DIR}/llama_engine_decode.cpp"
        src/main.cpp
    )
    target_include_directories(qwen-pinyin-daemon PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )

    if(LLAMA_CPP_DIR AND EXISTS "${LLAMA_CPP_DIR}/include/llama.h")
        get_filename_component(LLAMA_CPP_ABS "${LLAMA_CPP_DIR}" ABSOLUTE)
        set(LLAMA_BUILD_DIR "${LLAMA_CPP_ABS}/build" CACHE PATH "Path to llama.cpp build directory")
        if(EXISTS "${LLAMA_BUILD_DIR}/bin")
            set(LLAMA_LIB_DIR "${LLAMA_BUILD_DIR}/bin")
        else()
            set(LLAMA_LIB_DIR "${LLAMA_BUILD_DIR}")
        endif()

        target_include_directories(qwen-pinyin-daemon PRIVATE
            "${LLAMA_CPP_ABS}/include"
            "${LLAMA_CPP_ABS}/ggml/include"
        )
        target_compile_definitions(qwen-pinyin-daemon PRIVATE
            LLAMA_BACKEND_DIR="${LLAMA_LIB_DIR}"
        )
        target_link_directories(qwen-pinyin-daemon PRIVATE
            "${LLAMA_LIB_DIR}"
        )
        target_link_libraries(qwen-pinyin-daemon PRIVATE
            qwen_pinyin_core
            llama
            ggml
            ggml-base
            Threads::Threads
        )
        set_target_properties(qwen-pinyin-daemon PROPERTIES
            BUILD_RPATH "${LLAMA_LIB_DIR}"
            INSTALL_RPATH "$ORIGIN;${LLAMA_LIB_DIR}"
        )
    else()
        find_package(llama REQUIRED)
        target_link_libraries(qwen-pinyin-daemon PRIVATE
            qwen_pinyin_core
            llama
            Threads::Threads
        )
    endif()
endif()

enable_testing()
add_executable(test_daemon_units
    "${NEXIME_NATIVE_DIR}/test_units.cpp"
)
target_link_libraries(test_daemon_units PRIVATE
    qwen_pinyin_core
)
add_test(NAME test_daemon_units COMMAND test_daemon_units)
