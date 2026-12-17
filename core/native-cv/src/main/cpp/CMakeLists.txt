cmake_minimum_required(VERSION 3.22.1)
project(yaps_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(
    yaps_native
    SHARED
    native_jni.cpp
    line_snap_engine.cpp
    text_unskew_engine.cpp
    mesh_warp_engine.cpp
    inpaint_filter_engine.cpp
    content_isolation_engine.cpp
    ccitt_mrc_engine.cpp
)

target_compile_options(
    yaps_native
    PRIVATE
    -O3
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

# Google Play requires 16 KB page-size-compatible native libraries (Android 15+ devices).
# NDK r26 still defaults to 4 KB ELF segment alignment, so align LOAD segments explicitly.
target_link_options(
    yaps_native
    PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

target_link_libraries(
    yaps_native
    PRIVATE
    jnigraphics
    log
    m
    z
)
