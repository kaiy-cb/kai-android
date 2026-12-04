cmake_minimum_required(VERSION 3.22)
project(kai_guard LANGUAGES C CXX)

add_library(kai_guard SHARED
    kai_guard.cpp
    tweetnacl/tweetnacl.c
    tweetnacl/randombytes_stub.c)

target_include_directories(kai_guard PRIVATE tweetnacl)
target_compile_features(kai_guard PRIVATE cxx_std_17)
target_compile_options(kai_guard PRIVATE -O2 -fvisibility=hidden -fvisibility-inlines-hidden -fno-exceptions -fno-rtti)
# OLLVM 混淆参数（当前标准 NDK 不支持 -mllvm -fla/-sub/-bcf；接 OLLVM NDK 时再打开）
# target_compile_options(kai_guard PRIVATE -mllvm -fla -mllvm -sub -mllvm -bcf)

find_library(log-lib log)
target_link_libraries(kai_guard ${log-lib})
