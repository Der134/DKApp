cmake_minimum_required(VERSION 3.22.1)
project(dkapp_llama_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 仅编译离线端侧翻译所需核心目标，禁用桌面/联网/OpenMP 模块
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)

set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK ON CACHE BOOL "" FORCE)

option(DKAPP_ENABLE_KLEIDIAI "Enable Arm KleidiAI kernels for controlled A/B benchmarking" OFF)
set(GGML_CPU_KLEIDIAI ${DKAPP_ENABLE_KLEIDIAI} CACHE BOOL "" FORCE)

# 针对第五代骁龙 8 至尊版 (Oryon: ARMv8.6+ dotprod / fp16 / bf16 / i8mm)
# 严禁静态加入 +sve/+sve2，避免 Oryon 无 SVE 单元导致运行时 SIGILL
set(GGML_CPU_ARM_ARCH "armv8.6-a+dotprod+fp16+bf16+i8mm" CACHE STRING "" FORCE)

get_filename_component(DKAPP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${DKAPP_ROOT}=.")

add_compile_options(-O3 -g0 -DNDEBUG -ffunction-sections -fdata-sections)

set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp llama_build)

if(TARGET mtmd)
    target_compile_options(mtmd PRIVATE -Os -g0 -ffunction-sections -fdata-sections)
endif()

add_library(llama_jni SHARED llama_jni.cpp llama_embed_jni.cpp llama_mtmd_jni.cpp)

target_include_directories(llama_jni PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp/ggml/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp/tools/mtmd
)

target_compile_options(llama_jni PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden -ffunction-sections -fdata-sections)
target_link_options(llama_jni PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--gc-sections" "-Wl,-s")

target_link_libraries(llama_jni PRIVATE
    mtmd
    llama
    ggml
    log
    android
)
