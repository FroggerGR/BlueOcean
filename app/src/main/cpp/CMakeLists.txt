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

# Qualcomm Hexagon NPU (HTP) offload when Hexagon SDK is provided
option(BLUEOCEAN_ENABLE_HEXAGON "Enable Qualcomm Hexagon NPU (HTP) offload on Snapdragon" OFF)
if(BLUEOCEAN_ENABLE_HEXAGON AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_HEXAGON=1)
endif()

# Vulkan GPU offload is opt-in only: Adreno Vulkan drivers suffer from DeviceLost /
# SurfaceFlinger compositor freezes on large batches & quantized matmuls on Android UMA.
option(BLUEOCEAN_ENABLE_VULKAN "Enable Vulkan GPU offload (opt-in)" OFF)
if(BLUEOCEAN_ENABLE_VULKAN)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
    add_compile_definitions(GGML_USE_VULKAN=1)
endif()

# Arm KleidiAI microkernels on ARM64 (default high-speed, freeze-free Snapdragon backend)
option(BLUEOCEAN_ENABLE_KLEIDIAI "Enable Arm KleidiAI microkernels on ARM64" ON)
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
