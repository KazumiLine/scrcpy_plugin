cmake_minimum_required(VERSION 3.22.1)
project(voicecapturefix_native)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(shadowhook REQUIRED CONFIG)

add_library(voicecapturefix_native SHARED
    capture_jni.cpp
    capture_aaudio.cpp
    capture_opensl.cpp
)

target_include_directories(voicecapturefix_native PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(voicecapturefix_native
    PRIVATE
        shadowhook::shadowhook
        aaudio
        OpenSLES
        log
)

target_link_options(voicecapturefix_native PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--gc-sections"
    "-Wl,-z,max-page-size=16384"
)
