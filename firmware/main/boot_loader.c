/* 让设备主动重启进 ROM 下载模式 —— 解决「每次烧录都要手动按 BOOT+RST」。
 *
 * 背景：本固件把内部 USB PHY 配成了 TinyUSB（HID+MSC），一旦跑起来，
 * USB-Serial-JTAG 的 COM 口就消失，esptool 找不到端口，只能手按按键。
 *
 * 做法：写 RTC_CNTL_FORCE_DOWNLOAD_BOOT 后立刻重启。这个标志位存在 RTC 域，
 * 复位不清，ROM 启动时看到它就跳过应用直接进下载模式；下载模式下 ROM 会重新
 * 把 USB PHY 交给 USB-Serial-JTAG，主机侧 1-2 秒内就能看到 COM 口。
 *
 * 🔴 关键坑（2026-12-08 真机踩到）：RTC 域标志**不会被 ROM 自动清除**，
 *    写一次之后每次复位都进下载模式，设备看起来「变砖」——应用永远起不来。
 *    所以这里用 NVS 记一个"待清除"标记：
 *      - 进下载模式前：写 NVS 标记 + 置 RTC 标志 + 重启
 *      - 下次应用启动：看到标记就清 RTC 标志 + 清标记
 *    烧录后第一次复位仍会进下载模式（因为标志还在），但**再复位一次**
 *    或由主机侧 esptool 的 hard-reset 之后就会正常进应用。
 *    为了让「烧完直接能用」，烧录脚本在烧完后再发一次复位即可。
 *
 * 🔴 只在维护命令里调用；进入后设备不再跑应用，直到下一次烧录 + 复位。 */

#include "boot_loader.h"

#ifndef KEYFERRY_HOST_TEST

#include "soc/rtc_cntl_reg.h"
#include "esp_system.h"
#include "esp_log.h"
#include "nvs.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "kf_boot";

#define KF_BOOT_NVS_NS  "keyferry"
#define KF_BOOT_NVS_KEY "dl_pending"

/* 单独跑一个任务再重启：调用方（BLE GATT 写回调）需要先把 CMD 的响应发出去，
 * 立刻重启会让主机侧看到「连接莫名断开」。给 400ms 缓冲。 */
static void boot_task(void *arg)
{
    (void)arg;
    vTaskDelay(pdMS_TO_TICKS(400));

    /* 先记标记，再置 RTC 标志：顺序不能反，否则中途断电会留下清不掉的标志 */
    nvs_handle_t h;
    if (nvs_open(KF_BOOT_NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, KF_BOOT_NVS_KEY, 1);
        nvs_commit(h);
        nvs_close(h);
    } else {
        ESP_LOGE(TAG, "NVS 打不开，无法记录待清除标记");
    }

    ESP_LOGW(TAG, "远程命令：重启进 ROM 下载模式");
    REG_WRITE(RTC_CNTL_OPTION1_REG, RTC_CNTL_FORCE_DOWNLOAD_BOOT);
    esp_restart();
}

void kf_enter_bootloader(void)
{
    if (xTaskCreate(boot_task, "kf_boot", 3072, NULL, 5, NULL) != pdPASS) {
        /* 起不了任务就同步做，宁可丢一条日志也要让命令生效 */
        REG_WRITE(RTC_CNTL_OPTION1_REG, RTC_CNTL_FORCE_DOWNLOAD_BOOT);
        esp_restart();
    }
}

void kf_bootloader_clear_pending(void)
{
    nvs_handle_t h;
    if (nvs_open(KF_BOOT_NVS_NS, NVS_READWRITE, &h) != ESP_OK) { return; }

    uint8_t pending = 0;
    if (nvs_get_u8(h, KF_BOOT_NVS_KEY, &pending) == ESP_OK && pending) {
        /* 上一次是「远程进下载模式」，标志位还留在 RTC 域里，必须清掉，
         * 否则下次复位又会进下载模式（表现为设备一直不跑应用）。 */
        REG_WRITE(RTC_CNTL_OPTION1_REG, 0);
        nvs_set_u8(h, KF_BOOT_NVS_KEY, 0);
        nvs_commit(h);
        ESP_LOGW(TAG, "已清除 FORCE_DOWNLOAD_BOOT 标志");
    }
    nvs_close(h);
}

#else  /* KEYFERRY_HOST_TEST */

void kf_enter_bootloader(void) {}
void kf_bootloader_clear_pending(void) {}

#endif
