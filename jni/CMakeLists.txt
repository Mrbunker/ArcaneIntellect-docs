cmake_minimum_required(VERSION 3.22.1)
project(ai_engine LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF)

# Link upstream targets so their private static dependencies follow the pinned versions.
set(GGML_NATIVE OFF)
set(GGML_OPENMP OFF)
set(SHERPA_ONNX_ENABLE_TTS OFF CACHE BOOL "")
set(SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION OFF CACHE BOOL "")
set(SHERPA_ONNX_ENABLE_PORTAUDIO OFF CACHE BOOL "")
set(SHERPA_ONNX_ENABLE_WEBSOCKET OFF CACHE BOOL "")
set(SHERPA_ONNX_ENABLE_BINARY OFF CACHE BOOL "")
set(SHERPA_ONNX_BUILD_C_API_EXAMPLES OFF CACHE BOOL "")
add_subdirectory("${LLAMA_SRC}" llama EXCLUDE_FROM_ALL)
add_subdirectory("${SHERPA_SRC}" sherpa EXCLUDE_FROM_ALL)

add_library(ai_engine SHARED llama_bridge.cpp sherpa_bridge.cpp)
target_compile_options(ai_engine PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(ai_engine PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -Wl,--no-undefined)
target_link_libraries(ai_engine PRIVATE llama sherpa-onnx-c-api android log)
