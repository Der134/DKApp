cmake_minimum_required(VERSION 3.22.1)
project(dkapp_atomic_rename_jni LANGUAGES C)

get_filename_component(DKAPP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${DKAPP_ROOT}=.")

add_library(dkapp_atomic_rename_jni SHARED atomic_rename_jni.c)
