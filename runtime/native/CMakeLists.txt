cmake_minimum_required(VERSION 3.22.1)
project(scrcpy_plugin_agent)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(shadowhook REQUIRED CONFIG)

enable_language(ASM)

set(GLASS_SOURCES
    glass/glass_pcm_pump.cpp
    glass/glass_aaudio.cpp
    glass/glass_audiorecord.cpp
    glass/glass_opensl.cpp
    agent/agent_init.cpp
    agent/agent_events.cpp
    agent/agent_jni.cpp
    agent/agent_camera.cpp
    agent/agent_camera_java.cpp
    agent/agent_bootstrap.cpp
    agent/agent_art_hook.cpp
    agent/agent_art_probe.cpp
    agent/agent_art_trampoline.cpp
    agent/agent_trampoline_arm64.S
    agent/agent_hook_stubs_arm64.S
    agent/agent_art_inline.cpp
    agent/agent_art_inline_arm64.S
    agent/agent_surface_native.cpp
    agent/agent_video.cpp
    agent/agent_targets.cpp
    agent/agent_direct_hook.cpp
    agent/agent_camera_parcel.cpp
)

add_library(agent SHARED ${GLASS_SOURCES})

target_include_directories(agent PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/glass
)

target_link_libraries(agent PRIVATE
    shadowhook::shadowhook
    aaudio
    OpenSLES
    log
    dl
    mediandk
    android
)

target_link_options(agent PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--gc-sections"
    "-Wl,-z,max-page-size=16384"
)

set_target_properties(agent PROPERTIES OUTPUT_NAME "agent")

add_executable(injector injector/injector.cpp injector/injector_hooks.cpp)
target_link_libraries(injector PRIVATE log dl)
target_link_options(injector PRIVATE "-Wl,-z,max-page-size=16384")
