cmake_minimum_required(VERSION 3.22.1)
project(omt_app CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Codec VMX (MIT, de Open Media Transport). En arm64 usa el camino NEON; -DARM64
# es lo que selecciona ese backend (sin él el codec compila y devuelve negro).
add_library(vmx SHARED
        vmx/vmxcodec.cpp
        vmx/vmxcodec_arm.cpp)

target_include_directories(vmx PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/vmx)
target_compile_options(vmx PRIVATE
        -O3
        -fPIC
        -DARM64
        -DANDROID
        -fms-extensions
        -fdeclspec
        -Wno-macro-redefined)

add_library(omt_app SHARED omt_bridge.cpp)

target_include_directories(omt_app PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/vmx)
target_compile_options(omt_app PRIVATE -fms-extensions -fdeclspec)

find_library(log_lib log)

target_link_libraries(omt_app vmx ${log_lib})
