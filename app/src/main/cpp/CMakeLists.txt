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

option(BLUEOCEAN_ENABLE_HEXAGON "Enable Qualcomm Hexagon NPU (HTP) offload on Snapdragon" OFF)
if(BLUEOCEAN_ENABLE_HEXAGON AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_HEXAGON=1)
endif()

option(BLUEOCEAN_ENABLE_VULKAN "Enable Vulkan GPU offload for Adreno" OFF)
option(BLUEOCEAN_ENABLE_KLEIDIAI "Enable Arm KleidiAI microkernels on ARM64" OFF)

# Self-contained Vulkan GPU bootstrap:
# Stock Android NDK omits Khronos C++ headers (vulkan/vulkan.hpp), causing CI builds to
# fall back to CPU-only (-DBLUEOCEAN_ENABLE_VULKAN=OFF -DBLUEOCEAN_ENABLE_KLEIDIAI=ON).
# When either Vulkan or KleidiAI max-perf mode is requested on arm64-v8a, automatically
# locate NDK glslc + libvulkan.so and fetch Khronos Vulkan-Headers directly in CMake so
# Adreno Vulkan GPU acceleration is compiled into libblueocean_llama.so.
set(_BO_USE_VULKAN OFF)
if(ANDROID_ABI STREQUAL "arm64-v8a" AND (BLUEOCEAN_ENABLE_VULKAN OR BLUEOCEAN_ENABLE_KLEIDIAI))
    if(NOT Vulkan_GLSLC_EXECUTABLE)
        find_program(_BO_GLSLC
            NAMES glslc
            HINTS
                "${ANDROID_NDK}/shader-tools/linux-x86_64"
                "${ANDROID_NDK}/shader-tools/darwin-x86_64"
                "${ANDROID_NDK}/shader-tools/windows-x86_64"
            NO_CMAKE_FIND_ROOT_PATH
        )
        if(_BO_GLSLC)
            set(Vulkan_GLSLC_EXECUTABLE "${_BO_GLSLC}" CACHE FILEPATH "Vulkan glslc" FORCE)
        endif()
    endif()

    if(Vulkan_GLSLC_EXECUTABLE)
        set(_BO_VK_INC "")
        if(EXISTS "${CMAKE_SYSROOT}/usr/include/vulkan/vulkan.hpp")
            set(_BO_VK_INC "${CMAKE_SYSROOT}/usr/include")
        else()
            set(_BO_VK_REPO "${CMAKE_BINARY_DIR}/vulkan-headers")
            if(NOT EXISTS "${_BO_VK_REPO}/include/vulkan/vulkan.hpp")
                message(STATUS "BlueOcean: fetching Khronos Vulkan-Headers for Android Adreno GPU offload...")
                execute_process(
                    COMMAND git clone --depth 1 https://github.com/KhronosGroup/Vulkan-Headers.git "${_BO_VK_REPO}"
                    RESULT_VARIABLE _BO_VK_CLONE_RC
                )
            endif()
            if(EXISTS "${_BO_VK_REPO}/include/vulkan/vulkan.hpp")
                set(_BO_VK_INC "${_BO_VK_REPO}/include")
            endif()
        endif()

        if(_BO_VK_INC)
            set(Vulkan_INCLUDE_DIR "${_BO_VK_INC}" CACHE PATH "Vulkan include dir" FORCE)
            include_directories(BEFORE SYSTEM "${_BO_VK_INC}")
            if(NOT Vulkan_LIBRARY)
                find_library(_BO_VK_LIB NAMES vulkan)
                if(_BO_VK_LIB)
                    set(Vulkan_LIBRARY "${_BO_VK_LIB}" CACHE FILEPATH "Vulkan library" FORCE)
                endif()
            endif()
            set(_BO_USE_VULKAN ON)
            set(GGML_VULKAN ON CACHE BOOL "" FORCE)
            add_compile_definitions(GGML_USE_VULKAN=1)
            message(STATUS "BlueOcean: Vulkan GPU ENABLED (include=${Vulkan_INCLUDE_DIR}, glslc=${Vulkan_GLSLC_EXECUTABLE}, lib=${Vulkan_LIBRARY})")
        else()
            message(WARNING "BlueOcean: vulkan.hpp unavailable; continuing without Vulkan GPU")
        endif()
    endif()
endif()

if(BLUEOCEAN_ENABLE_KLEIDIAI AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_KLEIDIAI=1)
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
)
