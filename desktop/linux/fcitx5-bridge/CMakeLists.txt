cmake_minimum_required(VERSION 3.20)
project(fcitx5_nexime LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

find_package(Fcitx5Core REQUIRED)
find_package(Fcitx5Module REQUIRED COMPONENTS Wayland)
find_package(nlohmann_json REQUIRED)
find_package(Threads REQUIRED)
find_package(PkgConfig REQUIRED)

pkg_check_modules(WaylandClient REQUIRED IMPORTED_TARGET wayland-client)
include(CheckCXXSymbolExists)
set(CMAKE_REQUIRED_LIBRARIES PkgConfig::WaylandClient)
check_cxx_symbol_exists(wl_proxy_get_display "wayland-client.h" NEXIME_HAVE_WAYLAND_PROXY_DISPLAY)
check_cxx_symbol_exists(wl_display_dispatch_queue_timeout "wayland-client.h" NEXIME_HAVE_WAYLAND_DISPATCH_TIMEOUT)
unset(CMAKE_REQUIRED_LIBRARIES)
pkg_check_modules(WaylandProtocols REQUIRED wayland-protocols)
pkg_get_variable(WAYLAND_PROTOCOLS_DIR wayland-protocols pkgdatadir)
find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)

set(WAYLAND_GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/wayland-gen")
file(MAKE_DIRECTORY "${WAYLAND_GEN_DIR}")

function(nexime_wayland_protocol OUT_VAR XML_PATH BASENAME)
    set(HDR "${WAYLAND_GEN_DIR}/${BASENAME}-client-protocol.h")
    set(SRC "${WAYLAND_GEN_DIR}/${BASENAME}-protocol.c")
    add_custom_command(
        OUTPUT "${HDR}"
        COMMAND "${WAYLAND_SCANNER}" client-header "${XML_PATH}" "${HDR}"
        DEPENDS "${XML_PATH}"
        VERBATIM
    )
    add_custom_command(
        OUTPUT "${SRC}"
        COMMAND "${WAYLAND_SCANNER}" private-code "${XML_PATH}" "${SRC}"
        DEPENDS "${XML_PATH}"
        VERBATIM
    )
    set(${OUT_VAR} "${HDR}" "${SRC}" PARENT_SCOPE)
endfunction()

nexime_wayland_protocol(
    WL_VIEWPORTER_SRCS
    "${WAYLAND_PROTOCOLS_DIR}/stable/viewporter/viewporter.xml"
    "viewporter"
)
nexime_wayland_protocol(
    WL_XDG_OUTPUT_SRCS
    "${WAYLAND_PROTOCOLS_DIR}/unstable/xdg-output/xdg-output-unstable-v1.xml"
    "xdg-output-unstable-v1"
)
nexime_wayland_protocol(
    WL_IM_V2_SRCS
    "${CMAKE_CURRENT_SOURCE_DIR}/protocols/input-method-unstable-v2.xml"
    "input-method-unstable-v2"
)

add_library(nexime SHARED
    src/nexime.cpp
    src/nexime_ipc_and_ui.cpp
    ${WL_VIEWPORTER_SRCS}
    ${WL_XDG_OUTPUT_SRCS}
    ${WL_IM_V2_SRCS}
)
set_target_properties(nexime PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "nexime"
)
target_include_directories(nexime PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/src
    ${WAYLAND_GEN_DIR}
)
target_link_libraries(nexime PRIVATE
    Fcitx5::Core
    Fcitx5::Module::Wayland
    PkgConfig::WaylandClient
    nlohmann_json::nlohmann_json
    Threads::Threads
)
target_compile_options(nexime PRIVATE -Wall -Wextra -Wno-unused-parameter)
if(NEXIME_HAVE_WAYLAND_PROXY_DISPLAY AND NEXIME_HAVE_WAYLAND_DISPATCH_TIMEOUT)
    target_compile_definitions(nexime PRIVATE NEXIME_HAVE_WAYLAND_CURSOR_PROBE)
endif()

option(NEXIME_BUILD_TESTS "Build headless bridge verification harness" ON)
if(NEXIME_BUILD_TESTS AND EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/tests/headless_harness.cpp")
    add_executable(test_nexime_headless
        tests/headless_harness.cpp
    )
    target_include_directories(test_nexime_headless PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )
    target_link_libraries(test_nexime_headless PRIVATE
        nexime
        Fcitx5::Core
        Fcitx5::Module::Wayland
        PkgConfig::WaylandClient
        nlohmann_json::nlohmann_json
        Threads::Threads
    )
    target_compile_options(test_nexime_headless PRIVATE -Wall -Wextra -Wno-unused-parameter)
endif()
