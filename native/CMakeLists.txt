cmake_minimum_required(VERSION 3.22)

project(surfloader LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 17)

if(NOT ANDROID)
  message(FATAL_ERROR "SurfLoader is built with the Android NDK toolchain")
endif()

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
  message(FATAL_ERROR "SurfLoader only supports arm64-v8a (got ${ANDROID_ABI})")
endif()

# Dobby is vendored under third_party/dobby. We only link the static target.
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
# Dobby's ELF symbol resolver does not compile against NDK r27 (upstream
# RuntimeModule layout mismatch) and is not used by the hooking API.
set(Plugin.SymbolResolver OFF CACHE BOOL "" FORCE)
# Only the static library is needed; skip building the shared one.
set(DOBBY_BUILD_SHARED OFF CACHE BOOL "" FORCE)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../third_party/dobby ${CMAKE_CURRENT_BINARY_DIR}/dobby EXCLUDE_FROM_ALL)

# ---------------------------------------------------------------------------
# Loader shared library (libsurfloader.so)
# ---------------------------------------------------------------------------
add_library(surfloader SHARED
  src/api.cpp
  src/config.cpp
  src/jni_entry.cpp
  src/loader.cpp
  src/log.cpp
  src/memory.cpp
  src/modules.cpp
  src/pattern.cpp
  src/ui.cpp
  src/unity_ui.cpp
)

target_include_directories(surfloader PRIVATE
  include
  src
  ../third_party/dobby/include
)

target_compile_options(surfloader PRIVATE
  -Wall
  -Wextra
  -Wno-unused-parameter
  -fvisibility=hidden
  -fvisibility-inlines-hidden
  -O2
)

target_link_libraries(surfloader PRIVATE
  dobby_static
  log
  dl
)

# 16 KB page-size devices (Android 15+): make sure LOAD segments align to 16 KB.
target_link_options(surfloader PRIVATE
  "-Wl,-z,max-page-size=16384"
  "-Wl,-z,common-page-size=16384"
  "-Wl,--exclude-libs,ALL"
  "-Wl,--gc-sections"
)

# ---------------------------------------------------------------------------
# Example embedded mod (libslmod_demo.so)
# ---------------------------------------------------------------------------
option(SURFLOADER_BUILD_DEMO "Build the example mod" ON)
option(SURFLOADER_DEMO_HOOK_EGL "Enable the demo mod's experimental eglSwapBuffers inline hook" OFF)
if(SURFLOADER_BUILD_DEMO)
  add_library(slmod_demo SHARED
    mods/demo_mod.cpp
  )
  target_include_directories(slmod_demo PRIVATE
    include
  )
  target_compile_options(slmod_demo PRIVATE
    -Wall
    -Wextra
    -fvisibility=hidden
    -O2
  )
  if(SURFLOADER_DEMO_HOOK_EGL)
    target_compile_definitions(slmod_demo PRIVATE SL_DEMO_HOOK_EGL=1)
  endif()
  target_link_libraries(slmod_demo PRIVATE dl log)
  target_link_options(slmod_demo PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
    "-Wl,--gc-sections"
  )
endif()
