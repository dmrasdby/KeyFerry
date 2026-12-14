cmake_minimum_required(VERSION 3.16)

# KeyFerry 固件顶层工程 —— ESP-IDF v5.x 标准工程结构。
# 外部组件由 main/idf_component.yml 交组件管理器拉取；具体编译规则全部交给 IDF 的 project.cmake，
# 这里不写任何编译选项，避免与 IDF 自身的工具链配置冲突。
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
project(keyferry)
