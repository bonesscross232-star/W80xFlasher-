cmake_minimum_required(VERSION 3.20)

# Мигалка W80x на официальном WM IoT SDK (wm_iot_sdk, v2.4-rc).
# Точка входа SDK — WM_IOT_SDK_PATH (см. scripts/wm_env.sh).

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

set(PROJECT_NAME w80x_blinky)

include("${SDK_PATH}/tools/cmake/project.cmake")
project(w80x_blinky)
append_srcs_dir(ADD_SRCS "src")
register_component()
