cmake_minimum_required(VERSION 3.22.1)
project(inkengine)

add_library(inkengine SHARED ink_engine.cpp)

target_compile_options(inkengine PRIVATE -O3 -std=c++17)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_link_options(inkengine PRIVATE "-Wl,-z,max-page-size=16384")
endif()

find_library(jnigraphics-lib jnigraphics)
find_library(log-lib log)

target_link_libraries(inkengine ${jnigraphics-lib} ${log-lib} m)

