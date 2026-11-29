cmake_minimum_required(VERSION 3.22.1)
project("truelens_native" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(truelens_native SHARED
    truelens_optical_native.cpp
)

target_compile_options(truelens_native PRIVATE
    -O3
    -ffast-math
    -fno-exceptions
    -fno-rtti
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(truelens_native PRIVATE
    -Wl,-z,max-page-size=16384
)

find_library(log-lib log)
target_link_libraries(truelens_native
    ${log-lib}
)
