cmake_minimum_required(VERSION 3.22.1)
project("gcsec" LANGUAGES C)

add_library(gcsec SHARED gcsec.c)

target_compile_options(gcsec PRIVATE
    -std=c11
    -O2
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -fno-asynchronous-unwind-tables
    -fno-unwind-tables
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(gcsec PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
    -Wl,--strip-all
)
