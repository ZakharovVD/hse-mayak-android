cmake_minimum_required(VERSION 3.22.1)
project(mayak_audio LANGUAGES C CXX)

add_library(mayak_audio SHARED jni.cpp vendor/ggwave/src/ggwave.cpp)
target_include_directories(mayak_audio PRIVATE vendor/ggwave/include)
target_compile_features(mayak_audio PRIVATE cxx_std_17)
target_compile_options(mayak_audio PRIVATE -O2 -fvisibility=hidden)
# Keep all shipped ELF binaries 16 KiB aligned, including ARMv7.
target_link_options(mayak_audio PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
