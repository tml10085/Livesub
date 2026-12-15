# 本地翻译用的 llama.cpp。源码在构建时按固定版本下载（不放进仓库）；
# 本地用 Gradle 构建时可以设置环境变量 LLAMA_CPP_DIR 指向已有的源码，免得每次下载
# （由 app/build.gradle.kts 传给 CMake；直接运行 cmake 时用 -DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP=…）。
cmake_minimum_required(VERSION 3.22)
project("livesub-llama" C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

include(FetchContent)
FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG        b13019
    GIT_SHALLOW    TRUE
)
FetchContent_GetProperties(llama_cpp)
if(NOT llama_cpp_POPULATED)
    FetchContent_Populate(llama_cpp)
endif()

set(GGML_SYSTEM_ARCH "ARM")
add_subdirectory(${llama_cpp_SOURCE_DIR} build-llama)

add_library(livesub-llama SHARED llama_jni.cpp)
target_compile_options(livesub-llama PRIVATE -Wno-deprecated-declarations)
target_include_directories(livesub-llama PRIVATE ${llama_cpp_SOURCE_DIR}/include ${llama_cpp_SOURCE_DIR}/ggml/include)
target_link_libraries(livesub-llama llama ggml android log)
