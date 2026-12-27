cmake_minimum_required(VERSION 3.20)

# Point WM_IOT_SDK_PATH to a checked-out WinnerMicro wm_iot_sdk tree.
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

# Project name for the SDK build system (wm.py reads set(PROJECT_NAME ...)).
set(PROJECT_NAME w80x_read_flash_test)

include("${SDK_PATH}/tools/cmake/project.cmake")
project(w80x_read_flash_test)
