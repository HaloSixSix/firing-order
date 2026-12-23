cmake_minimum_required(VERSION 3.22.1)
project(firingorder LANGUAGES CXX)

# The whole simulation is the one source file at the top of the repository; bridge.cpp includes it.
add_library(firingorder SHARED bridge.cpp)
target_compile_features(firingorder PRIVATE cxx_std_17)
target_compile_options(firingorder PRIVATE -O2 -Wall -Wextra -Wno-unused-function)
target_link_libraries(firingorder PRIVATE aaudio log)
