#ifndef KF_WIFI_STA_H
#define KF_WIFI_STA_H

#include <stdbool.h>
#include <stddef.h>

/* 手机热点链路：ESP32 作 STA + HTTP server。
 * 🔴 只实现协议规范 §9 四个端点；不提供 /api/wifi，不传源码。
 * 🔴 mDNS 已于 2026-12-10 移除：主动广播设备名和固件版本是净负面，
 *    PC 侧靠 BLE STATUS 的 ip 字段拿地址即可。 */

void wifi_sta_start(void);
void wifi_sta_stop(void);
bool wifi_sta_is_up(void);

/* 当前 STA 的 IPv4 字符串（如 "192.168.0.42"）。未连上时返回 "0.0.0.0"。
 * 供 STATUS 上报，PC/App 靠这个字段找到设备做 WiFi 烧录。 */
void wifi_sta_get_ip(char *out, size_t cap);

/* 维护用：让设备连到指定 Wi-Fi（局域网/手机热点）并开 HTTP OTA 端点。
 * 与 wifi_sta_start 的区别：这里接受内联凭据、不写 NVS、并在服务器上
 * 额外注册 POST /api/ota。用于开发期烧录 —— 设备与 PC 在同一局域网，
 * PC 不需要切 Wi-Fi，也就不会断掉其它网络连接。
 * 返回 0 成功。 */
int wifi_sta_start_lan_ota(const char *ssid, const char *pass);
int  wifi_sta_provision(const char *ssid, const char *pass);

/* ---- 常连模式（2026-12-09 新增，免按键烧录的基础）----
 *
 * 开机调用：用 NVS 里的凭据连局域网并一直保持，同时打开 POST /api/ota。
 * BLE 继续跑（靠 CONFIG_ESP_COEX_SW_COEXIST_ENABLE 共存），不切链路。
 *
 * 之后 PC 侧直接 `python tools/kf_ota_lan.py --no-ble` 烧录，
 * 全程不用碰设备、不用按键、不用先连 BLE。
 *
 * 返回 0 = 已启动（不代表已连上 AP）；-1 = 还没配过网（NVS 无凭据）。
 */
int  wifi_sta_start_always_on(void);
#endif
