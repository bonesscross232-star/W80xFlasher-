cmake_minimum_required(VERSION 3.20)

# Беспроводной мост W80x (Wi-Fi + TCP + OTA по протоколу WWB).
# Точка входа SDK — WM_IOT_SDK_PATH (см. scripts/wm_env.sh и README проекта).

if(NOT SDK_PATH)
    if(DEFINED ENV{WM_IOT_SDK_PATH})
        set(SDK_PATH $ENV{WM_IOT_SDK_PATH})
    else()
        message(FATAL_ERROR "Set WM_IOT_SDK_PATH to the WinnerMicro wm_iot_sdk directory")
    endif()
endif()

if(NOT EXISTS "${SDK_PATH}/tools/cmake/project.cmake")
    message(FATAL_ERROR "Invalid SDK_PATH: tools/cmake/project.cmake was not found")
endif()

set(PROJECT_NAME w80x_wireless_bridge)

include("${SDK_PATH}/tools/cmake/project.cmake")
project(w80x_wireless_bridge)
