# host 端纯 C 单测：不需要 ESP-IDF，编译的是 main/ 下同一份算法源文件
cmake_minimum_required(VERSION 3.16)
project(keyferry_host_tests C)
set(CMAKE_C_STANDARD 11)
enable_testing()

add_compile_definitions(KEYFERRY_HOST_TEST)
include_directories(${CMAKE_CURRENT_SOURCE_DIR}/../../main)

set(COMMON
    ${CMAKE_CURRENT_SOURCE_DIR}/../../main/keyseq.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../main/logbuf.c
    ${CMAKE_CURRENT_SOURCE_DIR}/../../main/transport.c
    # 🔴 cfg.c 必须加：keyseq.c 的 kf_profile_cmd() 在纯逻辑区调 cfg_get_u32()
    # 读 profile_drive（P2 盘符改成运行时可配后引入）。缺了会 undefined reference。
    ${CMAKE_CURRENT_SOURCE_DIR}/../../main/cfg.c
)

foreach(t keyseq transport logbuf)
    add_executable(test_${t} test_${t}.c ${COMMON})
    add_test(NAME ${t} COMMAND test_${t})
endforeach()
