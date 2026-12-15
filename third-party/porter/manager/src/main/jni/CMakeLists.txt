# Adapted from Porter for Supernova. Only pairing and the shell starter are shipped.
cmake_minimum_required(VERSION 3.22)
project(supernova_porter)
set(CMAKE_CXX_STANDARD 17)
add_link_options(-Wl,-z,max-page-size=16384)
find_package(boringssl REQUIRED CONFIG)
add_library(adb SHARED adb_pairing.cpp)
target_link_libraries(adb log boringssl::crypto_static)
add_executable(libporter.so starter.cpp)
