# SPDX-License-Identifier: Apache-2.0
cmake_minimum_required(VERSION 3.22)
project(liveos_edge LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT DEFINED LLAMA_CPP_DIR OR NOT DEFINED LLAMA_BUILD_COMMIT)
  message(FATAL_ERROR "Use build.sh to prepare the pinned source")
endif()
# Never take version metadata from the parent project surrounding the extracted archive.
set(CMAKE_DISABLE_FIND_PACKAGE_Git ON)
set(GIT_EXECUTABLE OFF CACHE STRING "" FORCE)
set(GIT_EXE OFF CACHE STRING "" FORCE)
set(LLAMA_BUILD_IS_DEV OFF)
set(BUILD_SHARED_LIBS OFF)
foreach(option_name IN ITEMS
    GGML_NATIVE GGML_OPENMP GGML_LLAMAFILE GGML_CPU_KLEIDIAI GGML_BACKEND_DL
    GGML_METAL GGML_RPC GGML_BLAS GGML_CCACHE LLAMA_BUILD_COMMON LLAMA_BUILD_TOOLS
    LLAMA_BUILD_TESTS LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER LLAMA_BUILD_APP
    LLAMA_BUILD_UI LLAMA_OPENSSL LLAMA_CONNECT LLAMA_USE_PREBUILT_UI LLAMA_SUBPROCESS)
  set(${option_name} OFF CACHE BOOL "" FORCE)
endforeach()
# Suppress developer machine paths in diagnostics embedded in release objects.
get_filename_component(EDGE_BUILD_ROOT "${LLAMA_CPP_DIR}" DIRECTORY)
add_compile_options("-ffile-prefix-map=${EDGE_BUILD_ROOT}=." "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=runner")
add_subdirectory("${LLAMA_CPP_DIR}" upstream EXCLUDE_FROM_ALL)
add_executable(liveos-infer liveos-infer.cpp)
target_link_libraries(liveos-infer PRIVATE llama)
target_include_directories(liveos-infer PRIVATE "${LLAMA_CPP_DIR}/vendor")
target_compile_options(liveos-infer PRIVATE -Wall -Wextra -Werror -ffunction-sections -fdata-sections)
if(LIVEOS_DOTPROD)
  target_compile_definitions(liveos-infer PRIVATE LIVEOS_DOTPROD=1)
endif()
if(ANDROID)
  target_link_options(liveos-infer PRIVATE -Wl,--gc-sections)
endif()
