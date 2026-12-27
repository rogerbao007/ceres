
cmake_minimum_required(VERSION 3.22)
project(ceres_ocl C)

add_library(ceres_ocl SHARED
        ocl_bridge.c
        ocl_jni.c
)

target_compile_options(ceres_ocl PRIVATE
        -O2 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter
)

find_library(log-lib log)
target_link_libraries(ceres_ocl PRIVATE ${log-lib} dl)
