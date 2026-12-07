cmake_minimum_required(VERSION 3.22.1)
project(mipulse C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp 源码目录：优先使用外部传入（便于复用同一份源码），否则用项目内 third_party
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/llama.cpp" CACHE PATH "llama.cpp source dir")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP     OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN     OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL     OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE  OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE     OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)

# 骁龙 8 至尊版（Oryon, ARMv8.7-A）确定支持的基线指令集，避免 SIGILL
if(ANDROID_ABI STREQUAL "arm64-v8a" AND NOT GGML_CPU_ARM_ARCH)
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+i8mm+fp16" CACHE STRING "" FORCE)
endif()

if(NOT EXISTS "${LLAMA_CPP_DIR}/include/llama.h")
    message(FATAL_ERROR "Missing pinned llama.cpp. Run: python tools/fetch_llama.py")
endif()
add_subdirectory("${LLAMA_CPP_DIR}" ${CMAKE_BINARY_DIR}/llama-build EXCLUDE_FROM_ALL)

set(JJ "${LLAMA_CPP_DIR}/common")
if(NOT EXISTS "${JJ}/jinja/parser.cpp")
    message(FATAL_ERROR "Missing pinned Jinja sources. Run: python tools/fetch_llama.py")
endif()
add_library(mipulse SHARED llama_jni.cpp
    ${JJ}/jinja/lexer.cpp ${JJ}/jinja/parser.cpp ${JJ}/jinja/runtime.cpp
    ${JJ}/jinja/value.cpp ${JJ}/jinja/string.cpp ${JJ}/unicode.cpp ${JJ}/json.cpp)
target_include_directories(mipulse PRIVATE "${JJ}")
target_link_libraries(mipulse PRIVATE llama vendor::nlohmann android log)

target_compile_options(mipulse PRIVATE -O3 -fvisibility=hidden -fexceptions -frtti)
set_target_properties(mipulse PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    # Android 15+ 要求 16KB 页对齐
    LINK_FLAGS "-Wl,-z,max-page-size=16384 -Wl,--gc-sections")
