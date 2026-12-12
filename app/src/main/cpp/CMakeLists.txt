cmake_minimum_required(VERSION 3.22.1)
project(dictsbox_native)

add_library(dictsbox_native SHARED dictsbox_native.cpp)

target_compile_features(dictsbox_native PRIVATE cxx_std_20)
target_compile_options(dictsbox_native PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(dictsbox_native PRIVATE
    -Wl,--gc-sections
    "-Wl,-z,relro"
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
target_link_libraries(dictsbox_native PRIVATE android log)
