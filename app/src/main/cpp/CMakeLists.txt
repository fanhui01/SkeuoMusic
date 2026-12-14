cmake_minimum_required(VERSION 3.22.1)
project(skeuoaa C CXX)

# 内置解码器：ALAC（Apple Apache-2.0）+ stb_vorbis + minimp3 + dr_wav。
# 系统 MediaCodec 解不了的格式（典型 m4a/ALAC）由此兜底。
set(BUILTIN_DEC_SRCS
        builtin_decoder.cpp
        third_party/stb_vorbis.c
        third_party/alac/ALACDecoder.cpp
        third_party/alac/ALACBitUtilities.c
        third_party/alac/EndianPortable.c
        third_party/alac/ag_dec.c
        third_party/alac/dp_dec.c
        third_party/alac/matrix_dec.c)

add_library(skeuoaa SHARED aaudio_out.cpp usbdac.cpp ${BUILTIN_DEC_SRCS})

# ALAC C 实现用标准 C99；C++ 编译器加 -fno-exceptions/-fno-rtti 对它无影响，
# 但 ag_dec/dp_dec 里有个别 C 写法需要 C 编译器（通过扩展名 .c 已自动走 C）。
target_include_directories(skeuoaa PRIVATE
        third_party
        third_party/alac)

target_link_libraries(skeuoaa
        aaudio
        log)

# Android 15 起存在 16KB 页设备（Play 也要求 targetSdk 35 的包支持）。
# NDK r26 默认仍按 4KB 对齐，必须显式把 LOAD 段对齐到 16KB，否则这些机器上
# dlopen 会直接失败（表现为 AAudio/USB 直出整体不可用）。
target_link_options(skeuoaa PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)

# release（RelWithDebInfo）用最小体积优化；strip 由打包期完成。
# 函数/数据各自成段 + 链接期 gc-sections，把没被引用到的代码段裁掉。
target_compile_options(skeuoaa PRIVATE
        $<$<CONFIG:RelWithDebInfo>:-Oz>
        -ffunction-sections
        -fdata-sections
        -fvisibility=hidden
        -fno-exceptions
        -fno-rtti)
target_link_options(skeuoaa PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,-z,relro
        -Wl,-z,now)
