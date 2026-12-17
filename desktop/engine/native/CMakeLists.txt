# yaps_native for the PC (yaps-desktop): the SAME C++ engines as the phone build
# (core/native-cv/src/main/cpp), with the desktop BitmapGuard from native_common.h.
cmake_minimum_required(VERSION 3.22)
project(yaps_native_desktop LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(JNI REQUIRED)

set(CV_SRC ${CMAKE_CURRENT_SOURCE_DIR}/../../../core/native-cv/src/main/cpp)
add_library(yaps_native SHARED
    ${CV_SRC}/native_jni.cpp
    ${CV_SRC}/line_snap_engine.cpp
    ${CV_SRC}/text_unskew_engine.cpp
    ${CV_SRC}/mesh_warp_engine.cpp
    ${CV_SRC}/inpaint_filter_engine.cpp
    ${CV_SRC}/content_isolation_engine.cpp
    ${CV_SRC}/ccitt_mrc_engine.cpp
    fast_math.cpp
    gpu_filter.cpp
    turbo_jpeg.cpp
    usb_drives_win32.cpp
)
target_include_directories(yaps_native PRIVATE ${CV_SRC} ${JNI_INCLUDE_DIRS})

# Same numeric contract as the phone: no fast-math, no FMA contraction. AVX2 code generation
# (Haswell+, 2013) with FMA disabled: wider vectors, identical IEEE results.
option(YAPS_AVX2 "Build for AVX2 CPUs" ON)
target_compile_options(yaps_native PRIVATE -O3 -ffp-contract=off -fno-fast-math -fno-math-errno -Wall -Wno-unused-parameter)
if(YAPS_AVX2)
    target_compile_options(yaps_native PRIVATE -mavx2 -mbmi -mbmi2 -mf16c -mpopcnt -mno-fma)
endif()
target_link_options(yaps_native PRIVATE -static -static-libgcc -static-libstdc++)
target_link_libraries(yaps_native PRIVATE z)
set_target_properties(yaps_native PROPERTIES PREFIX "")

# libjpeg-turbo 3.1.2 with NASM SIMD, linked statically (build-libjpeg-turbo.ps1 builds it into
# YAPS_TURBOJPEG_ROOT). Without it, turbo_jpeg.cpp falls back to loading turbojpeg.dll at runtime.
set(YAPS_TURBOJPEG_ROOT "$ENV{YAPS_TURBOJPEG_ROOT}" CACHE PATH "libjpeg-turbo install prefix (static, SIMD)")
if(YAPS_TURBOJPEG_ROOT AND EXISTS "${YAPS_TURBOJPEG_ROOT}/lib/libturbojpeg.a")
    target_compile_definitions(yaps_native PRIVATE YAPS_TURBOJPEG_STATIC=1)
    target_link_libraries(yaps_native PRIVATE "${YAPS_TURBOJPEG_ROOT}/lib/libturbojpeg.a")
    message(STATUS "yaps_native: static libjpeg-turbo from ${YAPS_TURBOJPEG_ROOT}")
else()
    message(STATUS "yaps_native: no static libjpeg-turbo (runtime turbojpeg.dll fallback)")
endif()
