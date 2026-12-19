cmake_minimum_required(VERSION 3.22.1)
project(ai_engine CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# 由 build.sh 传入：
#   LLAMA_SRC         llama.cpp 源码根目录
#   LLAMA_BUILD_DIR   llama.cpp 构建目录（产物 libllama.a / libcommon.a / libggml*.a）
#   SHERPA_SRC        sherpa-onnx 源码根目录
#   SHERPA_BUILD_DIR  sherpa-onnx 构建目录（产物 libsherpa-onnx-c-api.a 等）
if(NOT DEFINED LLAMA_SRC OR NOT DEFINED SHERPA_SRC)
    message(FATAL_ERROR "需要 -DLLAMA_SRC=... -DSHERPA_SRC=... （请通过 tools/native/build.sh 调用）")
endif()

set(LLAMA_INCLUDE_DIR "${LLAMA_SRC}")
set(LLAMA_COMMON_INCLUDE_DIR "${LLAMA_SRC}/common")
set(SHERPA_INCLUDE_DIR "${SHERPA_SRC}")
set(SHERPA_BUILD_INCLUDE_DIR "${SHERPA_BUILD_DIR}")

# ── 头文件搜索路径 ──
include_directories(
    "${LLAMA_INCLUDE_DIR}"
    "${LLAMA_COMMON_INCLUDE_DIR}"
    "${SHERPA_INCLUDE_DIR}"
    "${SHERPA_BUILD_INCLUDE_DIR}"
)

# ── 三方静态库 ──
# 注意：llama.cpp 的静态库可能按构建方式落在不同子目录，这里统一做一次 find；
# 找不到时让 CMake 直接报错，避免悄悄链接到缺失目标的空库。
function(ai_engine_find_static out_var lib_name)
    find_library(${out_var} NAMES ${lib_name}
        PATHS "${LLAMA_BUILD_DIR}" "${SHERPA_BUILD_DIR}"
              "${LLAMA_BUILD_DIR}/src" "${LLAMA_BUILD_DIR}/common"
              "${LLAMA_BUILD_DIR}/ggml/src"
              "${SHERPA_BUILD_DIR}/c-api" "${SHERPA_BUILD_DIR}/lib"
        NO_DEFAULT_PATH
    )
    if(NOT ${out_var})
        message(FATAL_ERROR "找不到静态库 ${lib_name}（检查 LLAMA_BUILD_DIR / SHERPA_BUILD_DIR）")
    endif()
endfunction()

ai_engine_find_static(LLAMA_LIB llama)
ai_engine_find_static(COMMON_LIB common)
ai_engine_find_static(GGML_BASE_LIB ggml-base)
ai_engine_find_static(GGML_CPU_LIB ggml-cpu)
# sherpa-onnx C API 及依赖的若干静态库；不同版本的目标名略有差异，逐个存在才加入
set(SHERPA_LIBS "")
foreach(lib_name
        sherpa-onnx-c-api
        sherpa-onnx-core
        kaldi-native-fbank-core
        kaldi-decoder-core
        sherpa-onnx-fst
        sherpa-onnx-fstfar
        sherpa-onnx-kaldifst-core
        kaldi-fst-archive
        ucd
        cxx-api
        onnxruntime)
    find_library(SH_LIB_${lib_name} NAMES ${lib_name}
        PATHS "${SHERPA_BUILD_DIR}" "${SHERPA_BUILD_DIR}/lib" "${SHERPA_BUILD_DIR}/c-api"
              "${SHERPA_BUILD_DIR}/_deps/onnxruntime-src/package/lib"
        NO_DEFAULT_PATH
    )
    if(SH_LIB_${lib_name})
        list(APPEND SHERPA_LIBS "${SH_LIB_${lib_name}}")
    else()
        message(STATUS "未找到 sherpa 依赖静态库 ${lib_name}（若链接缺符号请检查该名称）")
    endif()
endforeach()

# ── 目标：libai_engine.so ──
add_library(ai_engine SHARED
    llama_bridge.cpp
    sherpa_bridge.cpp
)

target_compile_options(ai_engine PRIVATE
    -O3 -DNDEBUG
    -fvisibility=hidden
    -ffunction-sections -fdata-sections
    -Wall -Wextra -Wno-unused-parameter
)

# 只导出 JNI 入口符号；其余符号隐藏，减小动态符号表
target_link_options(ai_engine PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384   # 16KB 页对齐（Android 15+ 要求）
)

target_link_libraries(ai_engine PRIVATE
    ${LLAMA_LIB}
    ${COMMON_LIB}
    ${GGML_BASE_LIB}
    ${GGML_CPU_LIB}
    ${SHERPA_LIBS}
    log
    android
    m
)

# 链接顺序：重复一遍核心库，解决静态库相互引用
target_link_libraries(ai_engine PRIVATE ${LLAMA_LIB} ${SHERPA_LIBS})
