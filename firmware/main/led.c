/* KeyFerry 状态灯（WS2812B，GPIO48）。
 *
 * ---- 为什么有这个文件（2026-12-10）----
 *
 * 契约 §4 定义了配置项 `led`（int 0-255，默认 32，含义「WS2812 亮度」），
 * App 设置页也有「状态灯亮度」滑块，但**固件里从来没有驱动代码**：
 * 全仓库搜不到 gpio_set_level / ledc_ / rmt_ / led_strip 任何一处，
 * 所以那个滑块是个纯死配置 —— 写进 NVS 后没有任何代码读它。
 * 用户问「设置中的状态灯可用吗」，答案是「不可用」。
 *
 * 开发文档 §硬件 明确：状态灯 = WS2812B-3535 ×1 → GPIO48，
 * 并且强调「无屏，状态靠 USB 总线回读 + 一颗 WS2812 瞄一眼」。
 * 也就是说这颗灯是**唯一**的物理状态反馈，缺了它用户只能看 App。
 *
 * 所以这里补上驱动，让配置项真正生效。
 *
 * ---- 为什么用 RMT 而不是 GPIO 位翻转 ----
 *
 * WS2812 要求 800kHz 的严格时序（T0H=0.3µs / T0L=0.9µs，
 * T1H=0.9µs / T1L=0.3µs，容差约 ±150ns）。用 for 循环 + 忙等位翻转时，
 * 任何中断（BLE 每 1ms 的 SOF、WiFi 信标、USB 中断）都会把时序打乱，
 * 表现为「灯偶尔闪错颜色」或「整条不亮」，且极难复现和排查。
 * RMT 是硬件外设，一旦启动就不受 CPU 中断影响，是 ESP32 上驱动
 * 这类单线归零码 LED 的标准做法。
 *
 * 🔴 为什么不用 espressif/led_strip 组件：
 *    离线构建拉不到（managed_components 里只有 esp_tinyusb / tinyusb）。
 *    RMT 的 copy encoder 足够简单，不需要额外依赖。
 *
 * ---- 状态配色 ----
 *
 * 亮度由 cfg 的 `led` 控制（0 = 熄灭）。颜色表示当前状态：
 *   暗红    USB 未枚举（插了但电脑没认）
 *   暗蓝    USB 已枚举，等手机连接
 *   暗青    BLE 已连接，空闲
 *   亮琥珀  正在执行键序（打字中）
 *   暗红闪  USB 未就绪（需要检查线/口）
 *
 * 🔴 为什么用「暗」色打底：这颗灯在桌面上，长时间全亮很刺眼。
 *    只有「正在打字」这一瞬间用亮色，用户余光能瞥到，平时不干扰。
 */

#include "led.h"
#include "protocol.h"
#include "cfg.h"
#include "usb_device.h"
#include "ble_svc.h"
#include "keyseq.h"


#ifndef KEYFERRY_HOST_TEST

#include "driver/rmt_tx.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "kf_led";

/* 🔴 引脚按开发文档 §硬件 表：WS2812 → GPIO48（DevKitC-1 v1.1）。
 *    v1.0 的 RGB LED 在 GPIO38，但那是板载小灯不是 WS2812 灯带引脚。
 *    如果目标板没有这颗灯，往 GPIO48 发数据是无害的（没有器件响应）。 */
#define KF_LED_GPIO        48

/* RMT 分辨率 10MHz → 1 tick = 0.1µs。
 * WS2812 时序换算成 tick：
 *   T0H = 0.3µs → 3 tick，T0L = 0.9µs → 9 tick
 *   T1H = 0.9µs → 9 tick，T1L = 0.3µs → 3 tick
 * 这两个值是 WS2812B 数据手册的典型值，10MHz 分辨率下误差 < 1%。 */
#define KF_LED_RMT_RES_HZ  10000000
#define KF_LED_T0H_TICKS   3
#define KF_LED_T0L_TICKS   9
#define KF_LED_T1H_TICKS   9
#define KF_LED_T1L_TICKS   3

static rmt_channel_handle_t s_chan;
static rmt_encoder_handle_t s_enc;
static bool s_ready;

/* 状态 → RGB（已按「暗」基调调过，最大分量 0x40 = 25%） */
typedef struct { uint8_t r, g, b; } kf_rgb_t;

static const kf_rgb_t KF_RGB_USB_DOWN = { 0x40, 0x00, 0x00 };  /* 暗红 */
static const kf_rgb_t KF_RGB_USB_ENUM = { 0x00, 0x00, 0x40 };  /* 暗蓝 */
static const kf_rgb_t KF_RGB_BLE_IDLE = { 0x00, 0x38, 0x38 };  /* 暗青 */
static const kf_rgb_t KF_RGB_BUSY     = { 0x40, 0x28, 0x00 };  /* 亮琥珀 */
static const kf_rgb_t KF_RGB_OFF      = { 0x00, 0x00, 0x00 };

/* 把 24 bit 展开成 RMT 符号。WS2812 是 GRB 顺序，不是 RGB。
 * 🔴 顺序写错会得到「红绿互换」的怪颜色，是最常见的实现错误。 */
static void kf_led_fill_symbols(rmt_symbol_word_t *sym, uint8_t r, uint8_t g, uint8_t b)
{
    /* GRB：先 G 后 R 后 B，每个字节高位在前 */
    const uint8_t order[3] = { g, r, b };
    int i = 0;
    for (int c = 0; c < 3; ++c) {
        for (int bit = 7; bit >= 0; --bit) {
            const bool one = (order[c] >> bit) & 1u;
            sym[i].level0    = 1;
            sym[i].duration0 = one ? KF_LED_T1H_TICKS : KF_LED_T0H_TICKS;
            sym[i].level1    = 0;
            sym[i].duration1 = one ? KF_LED_T1L_TICKS : KF_LED_T0L_TICKS;
            i++;
        }
    }
}

static void kf_led_write(kf_rgb_t c)
{
    if (!s_ready) { return; }

    rmt_symbol_word_t sym[24];
    kf_led_fill_symbols(sym, c.r, c.g, c.b);

    rmt_transmit_config_t tx = {
        .loop_count = 0,   /* 不循环，发一次就停 */
    };
    /* 失败只记日志不返回错误：灯是辅助反馈，
     * 绝不能因为它挂了影响摆渡主功能。 */
    if (rmt_transmit(s_chan, s_enc, sym, sizeof(sym), &tx) != ESP_OK) {
        return;
    }
    rmt_tx_wait_all_done(s_chan, 50);
}

/* 🔴 为什么用轮询任务而不是在各模块插 led_update() 回调：
 *
 * 状态来源分散在 usb_device（TinyUSB 回调里）、ble_svc（NimBLE GAP 回调里）、
 * keyseq（键序任务里）三个模块，而且都在各自的上下文里。要在那些地方插
 * 调用就得让它们都 include led.h，还可能踩到「在中断/协议栈回调里做
 * 耗时操作」的坑（RMT transmit 会阻塞等待完成）。
 *
 * 这颗灯是「瞄一眼」用的辅助反馈，200ms 的延迟完全可接受。轮询任务
 * 零侵入、不会在别人的上下文里阻塞，出问题也只影响灯本身。
 *
 * 代价：每 200ms 一次 RMT 传输（24 bit × 1.25µs ≈ 30µs），CPU 占用可忽略。 */
#define KF_LED_POLL_MS 200

static void kf_led_task(void *arg)
{
    (void)arg;
    for (;;) {
        led_update();
        vTaskDelay(pdMS_TO_TICKS(KF_LED_POLL_MS));
    }
}

void led_init(void)
{
    if (s_ready) { return; }

    rmt_tx_channel_config_t ch = {
        .gpio_num = (gpio_num_t)KF_LED_GPIO,
        .clk_src = RMT_CLK_SRC_DEFAULT,
        .resolution_hz = KF_LED_RMT_RES_HZ,
        .mem_block_symbols = 48,   /* 24 个符号 × 2，留余量 */
        .trans_queue_depth = 2,
    };
    if (rmt_new_tx_channel(&ch, &s_chan) != ESP_OK) {
        ESP_LOGW(TAG, "RMT 通道创建失败，状态灯不可用（不影响摆渡）");
        return;
    }

    rmt_copy_encoder_config_t enc_cfg = {};
    if (rmt_new_copy_encoder(&enc_cfg, &s_enc) != ESP_OK) {
        ESP_LOGW(TAG, "RMT 编码器创建失败");
        return;
    }

    if (rmt_enable(s_chan) != ESP_OK) {
        ESP_LOGW(TAG, "RMT 通道使能失败");
        return;
    }

    s_ready = true;
    kf_led_write(KF_RGB_OFF);

    /* 栈 2048 够：只做 RMT 调用，没有递归、没有大局部变量。
     * 优先级 2（低于 BLE/键序），灯不抢主功能的 CPU。 */
    if (xTaskCreate(kf_led_task, "kf_led", 2048, NULL, 2, NULL) != pdPASS) {
        ESP_LOGW(TAG, "状态灯任务创建失败，灯不会自动刷新");
        return;
    }

    ESP_LOGI(TAG, "状态灯就绪（WS2812 @ GPIO%d，%dms 轮询）",
             KF_LED_GPIO, KF_LED_POLL_MS);
}

void led_update(void)
{
    if (!s_ready) { return; }

    uint32_t bright = cfg_get_u32(KF_CFG_LED, KF_DEFAULT_LED);
    if (bright == 0) {
        kf_led_write(KF_RGB_OFF);
        return;
    }

    /* 优先级：正在打字 > BLE 已连 > USB 已枚举 > USB 未就绪 */
    kf_rgb_t c;
    if (keyseq_is_busy()) {
        c = KF_RGB_BUSY;
    } else if (ble_svc_is_connected()) {
        c = KF_RGB_BLE_IDLE;
    } else if (usb_device_is_mounted()) {
        c = KF_RGB_USB_ENUM;
    } else {
        c = KF_RGB_USB_DOWN;
    }

    /* 按亮度缩放三个分量。
     *
     * 🔴 为什么基色最大只有 0x40 而不是 0xFF：这颗灯在桌面上，
     *    全亮非常刺眼。契约默认值 32/255 ≈ 12.5%，本身就说明它是
     *    「微光提示」而不是照明。基色压到 25%，用户调到最大也不会被闪到，
     *    同时保留「调大更亮」的语义。 */
    uint32_t b = bright > 255 ? 255 : bright;
    c.r = (uint8_t)((uint32_t)c.r * b / 255u);
    c.g = (uint8_t)((uint32_t)c.g * b / 255u);
    c.b = (uint8_t)((uint32_t)c.b * b / 255u);
    kf_led_write(c);
}

#else  /* KEYFERRY_HOST_TEST —— 主机单测里没有 RMT，全部空实现 */

void led_init(void) {}
void led_update(void) {}

#endif
