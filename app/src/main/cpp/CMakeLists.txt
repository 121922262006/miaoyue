# llama_jni —— com.dsh.comic 的 llama.cpp JNI 封装。
#
# 布局：
#   cpp/CMakeLists.txt      本文件
#   cpp/llama_jni.cpp       JNI 实现
#   cpp/llama.cpp/          vendored llama.cpp（git clone，不进版本库，见 .gitignore）
#
# 关键取舍：
# - 只编 libllama（core）：common/examples/tools/server 一律关 —— 都是可执行
#   程序和测试，编了白耗 10 分钟。JNI 直接贴 llama.h C API，不依赖 common。
# - GGML_OPENMP=OFF：NDK 没有 libomp，开着会在链接期炸。
# - GGML_LLAMAFILE=OFF：sgemm 后端在部分 NDK/ABI 组合下编译失败，且收益小。
# - BUILD_SHARED_LIBS=OFF：ggml 静态链进 libllama_jni.so，APK 只多一个 .so。
#   （多 .so 还会踩 16KB page align 的坑，静态一份最省心。）
cmake_minimum_required(VERSION 3.22)
project(llama_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP     OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL          OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP         OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE      OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE         OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp)

add_library(llama_jni SHARED llama_jni.cpp)
target_link_libraries(llama_jni PRIVATE llama log)
target_include_directories(llama_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/include)

# 崩溃时 logcat 里能看到符号
target_compile_options(llama_jni PRIVATE -g)
