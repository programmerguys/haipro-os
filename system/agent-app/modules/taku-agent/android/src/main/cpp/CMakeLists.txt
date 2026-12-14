cmake_minimum_required(VERSION 3.22.1)
project(taku_region LANGUAGES CXX)

find_package(fbjni REQUIRED CONFIG)
find_package(ReactAndroid REQUIRED CONFIG)
find_package(hermes-engine REQUIRED CONFIG)

add_library(taku_region SHARED RegionEvaluator.cpp)
target_compile_features(taku_region PRIVATE cxx_std_20)
target_compile_options(taku_region PRIVATE -fvisibility=hidden -Wall -Werror)
target_link_libraries(taku_region PRIVATE hermes-engine::hermesvm ReactAndroid::jsi)
target_link_options(taku_region PRIVATE -Wl,-z,defs,-z,max-page-size=16384)
