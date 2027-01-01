# 固件源文件平铺在 main/。公共头文件（event_codes.h / protocol.h / *.h）刻意不引用 ESP-IDF 头，
# 这样 test/host 的纯 C 单测能复用同一份常量与算法，而不是另抄一份镜像实现。
# REQUIRES 全部为 ESP-IDF v5.x 内置组件；espressif/esp_tinyusb 由 idf_component.yml 声明，
# 组件管理器会自动把它加入本组件的依赖与头文件搜索路径，无需在此重复写组件名。
# NimBLE 在 CONFIG_BT_NIMBLE_ENABLED=y 时由 bt 组件提供（host/ble_hs.h、nimble/nimble_port.h 等）。
idf_component_register(
    SRCS
        "app_main.c"
        "usb_device.c"
        "keyseq.c"
        "ble_svc.c"
        "wifi_sta.c"
        "transport.c"
        "cfg.c"
        "logbuf.c"
        "macro.c"
        "ota.c"
        "script_link.c"
        "msc_ramdisk.c"
        "boot_loader.c"
        "led.c"
    INCLUDE_DIRS "."
    REQUIRES
        bt
        nvs_flash
        esp_wifi
        esp_netif
        esp_event
        esp_http_server
        esp_partition
        app_update
        esp_timer
        esp_driver_rmt
        driver
        esp_hw_support
        json
        freertos
)

# 🔴 收紧 cJSON 递归深度（2026-12-10，按 cJSON 官方 README 对嵌入式场景的建议）。
#
# 背景：ESP-IDF 内置 cJSON 是递归下降解析器（parse_value → parse_object/array
# → parse_value），深度只受 CJSON_NESTING_LIMIT 限制，默认 1000。
# 而本项目的 JSON 解析跑在 NimBLE host 任务里，那个栈只有 4096 字节
# （CONFIG_BT_NIMBLE_HOST_TASK_STACK_SIZE）。约 60~100 层嵌套
# （不到 200 字节载荷）就足以击穿 4KB 栈 —— 手机发一条
# {"c":"[[[[[[..."} 就能让设备重启，且崩在协议栈任务里极难定位。
#
# 本项目的 4 个 JSON 特征（CMD / MACRO / CFG / WIFI）全是**扁平对象**，
# 契约 §4/§5 明确如此，8 层绰绰有余。
#
# 🔴 注意：必须设在 json 组件的 target 上才有效。设在 main 上只影响
#    main/*.c 的预处理，cJSON.c 本身仍用默认 1000（递归检查发生在 cJSON.c
#    内部）。另外 ble_svc.c 的 kf_json_depth_ok() 还有一道代码层预检，
#    两者互为保险（代码层一定生效，CMake 层视 IDF 版本而定）。
idf_component_get_property(kf_json_lib json COMPONENT_LIB)
if(kf_json_lib)
    target_compile_definitions(${kf_json_lib} PRIVATE CJSON_NESTING_LIMIT=8)
else()
    message(WARNING "拿不到 json 组件的 target，CJSON_NESTING_LIMIT 未收紧；"
                    "依赖 ble_svc.c 的 kf_json_depth_ok() 代码层防护")
endif()
