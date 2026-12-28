cmake_minimum_required(VERSION 3.22.1)
project(blueocean_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Enforce 16 KB ELF page alignment (Android 15/16 & Play 2027 compliance)
add_link_options("-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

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
