/* OTA：esp_ota_begin / esp_ota_write / esp_ota_end / esp_ota_set_boot_partition。
 * 分区表已定稿 2×4MB ota_0/ota_1（契约 §10）。
 * 🔴 改分区表需整片 USB 烧录，OTA 更新不了分区表。
 *
 * 调用顺序与 ESP-IDF 官方示例一致（examples/system/ota/native_ota_example）：
 *   esp_ota_get_next_update_partition → esp_ota_begin → esp_ota_write(循环)
 *   → esp_ota_end → esp_ota_set_boot_partition → esp_restart
 * 「运行分区 vs 目标分区不同」由 esp_ota_begin 内部保证，不必自己写。
 *
 * 🔴 2026-12-10 按审查补齐三处官方做法：
 *   1. 加互斥锁 —— HTTP 与 BLE 两个入口同时刷写会写出混合镜像；
 *   2. 失败路径调 esp_ota_abort() —— 否则 ota_ops_entry_t 泄漏；
 *   3. 用 OTA_WITH_SEQUENTIAL_WRITES —— 避免一上来擦整个 4MB 分区（阻塞数秒）。
 *
 * 🔴 关于 PENDING_VERIFY：esp_ota_set_boot_partition 后新分区处于 PENDING_VERIFY，
 *    新固件若不调 esp_ota_mark_app_valid_cancel_rollback()，bootloader 会在下次
 *    复位时自动回滚 —— 表现为「OTA 说成功、重启后跑的仍是旧固件」。
 *    ⚠️ 但这依赖 CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=y，当前 sdkconfig 未开，
 *    该机制实际不生效（ota_mark_valid 成为死代码，坏固件也不会自动回滚）。
 *    要真正启用回滚保护，需在 sdkconfig.defaults 打开该选项。见 firmware/README。 */

#include "ota.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"

#ifndef KEYFERRY_HOST_TEST
#include "esp_ota_ops.h"
#include "esp_partition.h"
#include "esp_log.h"
#include "nvs.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static const char *TAG = "kf_ota";

static esp_ota_handle_t s_h;
static const esp_partition_t *s_target;
static bool s_active;

/* 🔴 跨链路统一互斥（2026-12-10 新增）。
 * ota.c 是所有 OTA 入口的汇聚点：HTTP /api/ota 与 BLE 0x0008 都走这里。
 * 两路同时刷写会各自覆盖 s_h / s_target，导致两个固件字节流交错写进同一分区
 * → esp_image_verify 失败（分区留垃圾）或更糟：校验通过但内容是混合体。
 * 非阻塞抢锁，拿不到直接报忙，由调用方返回 409/错误码。 */
static SemaphoreHandle_t s_lock;

static bool ota_lock(void)
{
    if (!s_lock) {
        s_lock = xSemaphoreCreateMutex();
        if (!s_lock) { return false; }   /* 建不出锁就退化：不并发保护但至少能工作 */
    }
    return xSemaphoreTake(s_lock, 0) == pdTRUE;
}

static void ota_unlock(void)
{
    if (s_lock) { xSemaphoreGive(s_lock); }
}
#endif

int ota_begin(uint32_t size)
{
    (void)size;
    logbuf_append(KF_LV_I, KF_EVT_OTA_BEGIN, KF_LINK_BLE, 0, 0, 0, 0, 0);
#ifndef KEYFERRY_HOST_TEST
    if (!ota_lock()) {
        ESP_LOGW(TAG, "OTA 忙：另一路正在刷写");
        return -1;
    }
    /* 上一个会话若异常残留，先清掉再开新的 */
    if (s_active) {
        esp_ota_abort(s_h);
        s_active = false;
    }
    s_target = esp_ota_get_next_update_partition(NULL);
    if (!s_target) { ota_unlock(); return -1; }
    /* 🔴 OTA_WITH_SEQUENTIAL_WRITES：擦除随写递增，首字节延迟从数秒降到毫秒级。
     * 用 OTA_SIZE_UNKNOWN 会一次性擦整个 4MB 分区，期间 BLE/USB 全部卡住。
     * 官方 native_ota_example 用的就是 SEQUENTIAL_WRITES。 */
    esp_err_t err = esp_ota_begin(s_target, OTA_WITH_SEQUENTIAL_WRITES, &s_h);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_ota_begin 失败: %s", esp_err_to_name(err));
        s_target = NULL;
        ota_unlock();
        return -1;
    }
    s_active = true;
    return 0;
#else
    return 0;
#endif
}

int ota_write(const uint8_t *data, size_t n)
{
    if (!data || n == 0) { return -1; }
#ifndef KEYFERRY_HOST_TEST
    if (!s_active) { return -1; }
    esp_err_t err = esp_ota_write(s_h, data, n);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_ota_write 失败: %s", esp_err_to_name(err));
        return -1;
    }
    return 0;
#else
    return 0;
#endif
}

int ota_commit(void)
{
#ifndef KEYFERRY_HOST_TEST
    if (!s_active) { ota_unlock(); return -1; }
    esp_err_t err = esp_ota_end(s_h);   /* 内部做 esp_image_verify */
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_ota_end 失败: %s", esp_err_to_name(err));
        s_active = false;
        s_target = NULL;
        ota_unlock();
        logbuf_append(KF_LV_E, KF_EVT_OTA_FAIL, KF_LINK_BLE, 0, 0, 0, err, 0);
        return -1;
    }
    err = esp_ota_set_boot_partition(s_target);
    s_active = false;
    s_target = NULL;
    ota_unlock();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "set_boot_partition 失败: %s", esp_err_to_name(err));
        logbuf_append(KF_LV_E, KF_EVT_OTA_FAIL, KF_LINK_BLE, 0, 0, 0, err, 0);
        return -1;
    }
    /* 标记「刚 OTA」：下次启动默认关闭 WiFi（安全）。回滚机制未启用时 ota_mark_valid 检测不到，
     * 用 NVS 标记最可靠。 */
    {
        nvs_handle_t h;
        if (nvs_open("keyferry", NVS_READWRITE, &h) == ESP_OK) {
            nvs_set_u8(h, "just_ota", 1);
            nvs_commit(h);
            nvs_close(h);
        }
    }
#endif
    logbuf_append(KF_LV_I, KF_EVT_OTA_OK, KF_LINK_BLE, 0, 0, 0, 0, 0);
    return 0;
}

/* 中止当前 OTA 会话并释放资源（2026-12-10 新增）。
 * 🔴 所有失败路径都必须调它，否则 ota_ops_entry_t 泄漏 + 分区留在半写状态。
 * 官方 native_ota_example 的每条错误路径都有 esp_ota_abort()。 */
void ota_abort(void)
{
#ifndef KEYFERRY_HOST_TEST
    if (s_active) {
        esp_ota_abort(s_h);
        s_active = false;
        s_target = NULL;
    }
    ota_unlock();
#endif
}

/* 新固件启动后必须调用一次，否则 bootloader 下次复位会回滚。
 * 放在 app_main 最前面：只要跑到这行，就认为新固件"至少能启动"。
 * 🔴 不要挪到业务初始化之后 —— 那时若某项初始化失败重启，会被回滚，
 *    反而掩盖了真正的问题。 */
bool ota_mark_valid(void)
{
#ifndef KEYFERRY_HOST_TEST
    bool was_ota = false;
    const esp_partition_t *running = esp_ota_get_running_partition();
    esp_ota_img_states_t st;
    if (running && esp_ota_get_state_partition(running, &st) == ESP_OK) {
        if (st == ESP_OTA_IMG_PENDING_VERIFY) {
            esp_err_t err = esp_ota_mark_app_valid_cancel_rollback();
            ESP_LOGW(TAG, "新固件标记为有效：%s", esp_err_to_name(err));
            was_ota = true;   /* 本次启动是新固件首启（刚 OTA 过）→ 调用方据此默认关 WiFi */
        }
    }
    return was_ota;
#else
    return false;
#endif
}

int ota_rollback(void)
{
#ifndef KEYFERRY_HOST_TEST
    const esp_partition_t *running = esp_ota_get_running_partition();
    const esp_partition_t *boot = esp_ota_get_boot_partition();
    const esp_partition_t *prev = esp_ota_get_next_update_partition(running);
    if (!prev || prev == boot) { return -1; }
    if (esp_ota_set_boot_partition(prev) != ESP_OK) { return -1; }
#endif
    logbuf_append(KF_LV_W, KF_EVT_OTA_ROLLBACK, KF_LINK_BLE, 0, 0, 0, 0, 0);
    return 0;
}
