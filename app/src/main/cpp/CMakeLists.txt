cmake_minimum_required(VERSION 3.18)
project(omniink_spatialcore CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(omniink_spatialcore SHARED
    spatialcore_jni.cpp
    kernel/route_a_edt_pm.cpp
    kernel/fft_bragg.cpp)
target_include_directories(omniink_spatialcore PRIVATE kernel)

# Optimised in debug builds too: the kernel is unusably slow at -O0. No -m ISA flags, so every
# device of an ABI can run it.
target_compile_options(omniink_spatialcore PRIVATE -O3)

# Only the JNI entry points leave the library, not the static C++ runtime or the kernel.
target_link_options(omniink_spatialcore PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
set_target_properties(omniink_spatialcore PROPERTIES LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")

if(ANDROID)
    target_link_libraries(omniink_spatialcore PRIVATE log)
else()
    # Host build for JVM unit tests, from the same sources.
    target_include_directories(omniink_spatialcore PRIVATE
        "$ENV{JAVA_HOME}/include" "$ENV{JAVA_HOME}/include/linux")
    find_package(Threads REQUIRED)
    target_link_libraries(omniink_spatialcore PRIVATE Threads::Threads m)
endif()
