cmake_minimum_required(VERSION 3.22.1)
project(blueocean_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_SCAN_FOR_MODULES OFF CACHE BOOL "" FORCE)
set(CMAKE_BUILD_TYPE Release)

# Enforce 16 KB ELF page alignment (Android 15/16 & Play 2027 compliance)
add_link_options("-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

# Max-performance ARM64 Snapdragon flags (8 Gen 3 / 8 Elite: dotprod + fp16 + i8mm)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_AARCH64 ON CACHE BOOL "" FORCE)
endif()

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

# Never enable Adreno Vulkan by default (causes SurfaceFlinger freezes & VK_ERROR_DEVICE_LOST on Android UMA)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)

# Qualcomm Hexagon NPU (HTP) offload when Hexagon SDK is provided
option(BLUEOCEAN_ENABLE_HEXAGON "Enable Qualcomm Hexagon NPU (HTP) offload on Snapdragon" OFF)
if(BLUEOCEAN_ENABLE_HEXAGON AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_HEXAGON=1)
endif()

# Arm KleidiAI microkernels on ARM64 (runs alongside Adreno OpenCL for hybrid CPU+GPU execution)
option(BLUEOCEAN_ENABLE_KLEIDIAI "Enable Arm KleidiAI microkernels on ARM64" ON)
if(BLUEOCEAN_ENABLE_KLEIDIAI AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_KLEIDIAI=1)
endif()

# Qualcomm Adreno OpenCL GPU backend (official Snapdragon GPU path in llama.cpp)
# Uses Khronos OpenCL-Headers + static dlopen stub (libopencl-stub) so libblueocean_llama.so
# has zero DT_NEEDED on libOpenCL.so and safely falls back to CPU on non-OpenCL phones.
option(BLUEOCEAN_ENABLE_OPENCL "Enable Qualcomm Adreno OpenCL GPU offload on ARM64" ON)
set(BLUEOCEAN_OPENCL_READY FALSE)
if(BLUEOCEAN_ENABLE_OPENCL AND ANDROID_ABI STREQUAL "arm64-v8a")
    find_program(GIT_EXECUTABLE git)
    set(OPENCL_DEPS_DIR "${CMAKE_BINARY_DIR}/opencl_deps")
    set(OPENCL_HEADERS_DIR "${OPENCL_DEPS_DIR}/OpenCL-Headers")
    set(OPENCL_STUB_DIR "${OPENCL_DEPS_DIR}/libopencl-stub")
    set(OPENCL_STUB_OBJ "${OPENCL_DEPS_DIR}/libopencl.o")
    set(OPENCL_STUB_LIB "${OPENCL_DEPS_DIR}/libOpenCL.a")

    if(GIT_EXECUTABLE)
        if(NOT EXISTS "${OPENCL_HEADERS_DIR}/CL/cl.h")
            message(STATUS "BlueOcean: Cloning Khronos OpenCL-Headers for Adreno OpenCL GPU...")
            execute_process(
                COMMAND "${GIT_EXECUTABLE}" clone --depth 1 https://github.com/KhronosGroup/OpenCL-Headers.git "${OPENCL_HEADERS_DIR}"
                RESULT_VARIABLE _ocl_hdr_res
            )
        endif()
        if(NOT EXISTS "${OPENCL_STUB_DIR}/src/libopencl.c")
            message(STATUS "BlueOcean: Cloning libopencl-stub (Android dlopen OpenCL loader)...")
            execute_process(
                COMMAND "${GIT_EXECUTABLE}" clone --depth 1 https://github.com/krrishnarraj/libopencl-stub.git "${OPENCL_STUB_DIR}"
                RESULT_VARIABLE _ocl_stub_res
            )
        endif()
    endif()

    if(EXISTS "${OPENCL_HEADERS_DIR}/CL/cl.h" AND EXISTS "${OPENCL_STUB_DIR}/src/libopencl.c")
        if(NOT EXISTS "${OPENCL_STUB_LIB}")
            set(_ocl_target_flag "")
            if(CMAKE_C_COMPILER_TARGET)
                set(_ocl_target_flag "--target=${CMAKE_C_COMPILER_TARGET}")
            else()
                set(_ocl_target_flag "--target=aarch64-linux-android34")
            endif()
            set(_ocl_sysroot_flag "")
            if(CMAKE_SYSROOT)
                set(_ocl_sysroot_flag "--sysroot=${CMAKE_SYSROOT}")
            endif()
            message(STATUS "BlueOcean: Compiling static Android OpenCL dlopen stub (${OPENCL_STUB_LIB})...")
            execute_process(
                COMMAND "${CMAKE_C_COMPILER}"
                    ${_ocl_target_flag}
                    ${_ocl_sysroot_flag}
                    -O3 -fPIC -DCL_TARGET_OPENCL_VERSION=300
                    "-I${OPENCL_HEADERS_DIR}"
                    "-I${OPENCL_STUB_DIR}/include"
                    -c "${OPENCL_STUB_DIR}/src/libopencl.c"
                    -o "${OPENCL_STUB_OBJ}"
                RESULT_VARIABLE _ocl_cc_res
            )
            if(_ocl_cc_res EQUAL 0 AND EXISTS "${OPENCL_STUB_OBJ}")
                execute_process(
                    COMMAND "${CMAKE_AR}" rcs "${OPENCL_STUB_LIB}" "${OPENCL_STUB_OBJ}"
                    RESULT_VARIABLE _ocl_ar_res
                )
            endif()
        endif()

        if(EXISTS "${OPENCL_STUB_LIB}")
            set(OpenCL_INCLUDE_DIR "${OPENCL_HEADERS_DIR}" CACHE PATH "" FORCE)
            set(OpenCL_LIBRARY "${OPENCL_STUB_LIB}" CACHE FILEPATH "" FORCE)
            set(GGML_OPENCL ON CACHE BOOL "" FORCE)
            set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
            set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
            set(GGML_OPENCL_USE_ADRENO_BIN_KERNELS OFF CACHE BOOL "" FORCE)
            set(GGML_OPENCL_TARGET_VERSION 300 CACHE STRING "" FORCE)
            add_compile_definitions(GGML_USE_OPENCL=1 CL_TARGET_OPENCL_VERSION=300)
            set(BLUEOCEAN_OPENCL_READY TRUE)
            message(STATUS "BlueOcean: Qualcomm Adreno OpenCL GPU backend ENABLED (embedded kernels + KleidiAI CPU hybrid)")
        else()
            message(WARNING "BlueOcean: Failed to build static OpenCL stub; continuing with KleidiAI CPU only")
        endif()
    else()
        message(WARNING "BlueOcean: OpenCL headers/stub unavailable; continuing with KleidiAI CPU only")
    endif()
endif()

set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")
add_subdirectory(${LLAMA_DIR} llama_build EXCLUDE_FROM_ALL)

add_library(blueocean_llama SHARED
    blueocean_jni.cpp
)

target_include_directories(blueocean_llama PRIVATE
    ${LLAMA_DIR}/include
    ${LLAMA_DIR}/ggml/include
)

target_link_libraries(blueocean_llama PRIVATE
    llama
    ggml
    android
    log
    dl
)
