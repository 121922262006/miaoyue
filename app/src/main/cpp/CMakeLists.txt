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

# ★★★ 优化等级：ggml 必须 -O3，否则慢 1~2 个数量级（2026-10-20 真机实测）
#
# AGP 的 Debug 构建会把 CMAKE_BUILD_TYPE 设成 Debug，而 CMake 对 Debug 的
# 默认 flag 是 **只有 -g、没有 -O**（即 -O0）。C++ 侧因为 gradle 的 cppFlags
# 带了 -O2 侥幸躲过，但 **ggml 的核心 kernel 全是 C**：
#     ggml/src/ggml-quants.c
#     ggml/src/ggml-cpu/arch/arm/quants.c   ← Q4_K 反量化的手写 NEON intrinsics
# 实测它们的编译命令只有 `-g`。手写 intrinsics 在 -O0 下 clang 不做内联、
# 不做寄存器分配，每个循环变量都溢出到栈 —— 真机上 Sakura-1.5B Q4_K_M
# 生成只有 0.2 tok/s、prefill 22 秒/token（一次翻译 1000 秒）。
# 这个跟模型大小、指令集、内存都无关，纯编译配置问题。
#
# 用 CMAKE_C_FLAGS 而不是 CMAKE_C_FLAGS_DEBUG：前者对所有 config 生效，
# 且最终命令行是 `${CMAKE_C_FLAGS} ${CMAKE_C_FLAGS_DEBUG}`，
# 后追加的 -O3 会盖掉 Debug 的隐式 -O0，-g 仍保留（可调试、可看符号）。
set(CMAKE_C_FLAGS   "${CMAKE_C_FLAGS} -O3")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3")

add_subdirectory(llama.cpp)

add_library(llama_jni SHARED llama_jni.cpp)
target_link_libraries(llama_jni PRIVATE llama log)
target_include_directories(llama_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/include)

# 崩溃时 logcat 里能看到符号
target_compile_options(llama_jni PRIVATE -g)
