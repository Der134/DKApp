cmake_minimum_required(VERSION 3.22)
project(p18_jni_batch_eval LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(GGML_CUDA "Build p18_jni_batch_eval with CUDA backend" ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/llama.cpp llama_build)

add_executable(p18_jni_batch_eval main.cpp)

target_include_directories(p18_jni_batch_eval PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/llama.cpp/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/llama.cpp/ggml/include
)

target_compile_options(p18_jni_batch_eval PRIVATE -O2)

target_link_libraries(p18_jni_batch_eval PRIVATE
    llama
    ggml
)
