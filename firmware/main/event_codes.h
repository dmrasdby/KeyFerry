#ifndef KF_EVENT_CODES_H
#define KF_EVENT_CODES_H

/* 事件码与错误码逐字取自 docs/协议规范.md §6 / §7，是三端唯一契约。
 * 与 App 侧 EventCodes.kt 数值必须一致；改这里前先改契约，切勿在业务代码里写魔法数字。
 * 本头文件刻意只放整数宏，不引用任何 ESP-IDF 头文件，以便 test/host 纯 C 单测直接包含。 */

/* ---- §6 事件码：USB ---- */
#define KF_EVT_USB_ENUMERATED        1000  /* USB 已枚举 */
#define KF_EVT_USB_SOF_ACTIVE        1001  /* 主机活跃(SOF) */
#define KF_EVT_USB_SUSPEND           1002  /* USB 挂起 */
#define KF_EVT_USB_REMOVED           1003  /* USB 拔出 */

/* ---- §6 事件码：链路 ---- */
#define KF_EVT_BLE_CONNECTED         2000  /* BLE 已连接 */
#define KF_EVT_BLE_DISCONNECTED      2001  /* BLE 断开 */
#define KF_EVT_HOTSPOT_ON            2002  /* 热点链路启用 */
#define KF_EVT_HOTSPOT_OFF           2003  /* 热点链路关闭 */
#define KF_EVT_LINK_SWITCH           2004  /* 链路切换 */
#define KF_EVT_LINK_FAILED           2005  /* 链路失败 */
#define KF_EVT_BLE_ENCRYPTED         2006  /* BLE 配对/加密成功（已绑定） */
#define KF_EVT_BLE_ENC_FAIL          2007  /* BLE 加密失败（用户取消配对等） */
#define KF_EVT_BLE_ADV_RECOVER       2008  /* 广播看门狗纠正了「该广播却没广播」 */
#define KF_EVT_BLE_PAIR_DISP         2009  /* 配对进入 Passkey 流程 */
/* ---- 键序 3000~3099 ---- */
#define KF_EVT_KEYSEQ_EXPAND         3010  /* 模板展开结果：a1=步数, a2=rc, len=待敲字节数 */
/* 键序任务的输入诊断（2026-12-10 新增）。
 * 🔴 与 3010 分开：原来三处都写 3010，排查「展开只有 1 步」时
 * 分不清是哪一条，误导过一次。
 * a1=tpl 长度, a2=rc, seq=tpl 字节数, ms=mode[0], len=profile[0] */
#define KF_EVT_KEYSEQ_INPUT          3011
/* 键序收尾：a1=nfail（按键上报失败次数），a2=0xFFFF 标记 */
#define KF_EVT_KEYSEQ_NFAIL          3012
/* BLE 写入诊断：seq=实际拷贝字节数, len=mbuf 总长, a1=特征号（2026-12-10）
 * 🔴 独立于 3000（transport 内部收帧）：排查「发了新帧但 U 盘没变」时，
 * 需要区分「BLE 层收到多少」与「transport 层收到多少」。 */
#define KF_EVT_BLE_WRITE_IN          3013
#define KF_EVT_WIFI_CRED_OK          2100  /* 热点凭据下发成功 */
#define KF_EVT_WIFI_CRED_FAIL        2101  /* 凭据下发失败 */
#define KF_EVT_STA_GOT_IP            2102  /* STA 拿到 IP */
#define KF_EVT_STA_LOST              2103  /* STA 掉线 */

/* ---- §6 事件码：内容帧 ---- */
#define KF_EVT_FRAME_RECEIVED        3000  /* 收到内容帧 */
#define KF_EVT_REJECT_TOO_LONG       3001  /* 拒绝：超长 */
#define KF_EVT_REJECT_SEQ            3002  /* 拒绝：序号不递增 */
#define KF_EVT_DISK_WRITE_OK         3003  /* 写盘成功 */
#define KF_EVT_ENTER_READY           3004  /* 进入 READY */
#define KF_EVT_DISK_WRITE_FAIL       3005  /* 写盘失败 */

/* ---- §6 事件码：键序 ---- */
#define KF_EVT_KEYSEQ_START          4000  /* 键序开始 */
#define KF_EVT_KEYSEQ_STEP_FAIL      4001  /* 键序单步失败 */
#define KF_EVT_KEYSEQ_DONE           4002  /* 键序完成 */
#define KF_EVT_KEYSEQ_ABORT          4003  /* 键序中断 */
#define KF_EVT_KEYSEQ_USER_CANCEL    4004  /* 用户取消 */
#define KF_EVT_GO_REJECT_NOT_READY   4005  /* 非 READY 态拒绝 GO */

/* ---- §6 事件码：设置 / 常用文本 / 兜底 ---- */
#define KF_EVT_CFG_CHANGED           5000  /* 设置变更 */
#define KF_EVT_MACRO_SYNC            5001  /* 常用文本同步 */
#define KF_EVT_CLEAR_CLIP            5002  /* 清空剪贴板 */
#define KF_EVT_MOUSE_FALLBACK        5003  /* 鼠标兜底 */
#define KF_EVT_CMD_BOOTLOADER        5004  /* 收到远程进下载模式命令（维护用） */

/* ---- §6 事件码：日志 ---- */
#define KF_EVT_LOG_EXPORT            6000  /* 日志导出 */
#define KF_EVT_LOG_CLEAR             6001  /* 日志清空 */

/* ---- §6 事件码：OTA ---- */
#define KF_EVT_OTA_BEGIN             7000  /* OTA 开始 */
#define KF_EVT_OTA_OK                7001  /* OTA 成功 */
#define KF_EVT_OTA_FAIL              7002  /* OTA 失败 */
#define KF_EVT_OTA_ROLLBACK          7003  /* OTA 回滚 */
/* 7004 / 7005 原为「WiFi 烧录热点已启动 / 有客户端连上」，
 * 2026-12-10 删除 ota_ap（热点烧录）后作废，编号保留不复用。 */
#define KF_EVT_OTA_LAN_ON            7006  /* 局域网 OTA 模式已启动（维护用） */

/* ---- §6 事件码：权限 / 通用 ---- */
#define KF_EVT_PERMISSION_DENIED     8000  /* 权限被拒 */
#define KF_EVT_PERMISSION_GUIDE      8001  /* 权限引导显示 */
#define KF_EVT_GENERIC_ERROR         9000  /* 通用错误（契约未给专码的校验失败借用它，a1 带 §7 错误码） */

/* ---- §7 错误码（STATUS.err） ---- */
#define KF_ERR_NONE                  0     /* 无错误 */
#define KF_ERR_TOO_LONG              10    /* 内容超长 */
#define KF_ERR_SEQ_NOT_INC           11    /* 序号不递增 */
#define KF_ERR_LEN_MISMATCH          12    /* 载荷长度与帧头不符 */
#define KF_ERR_ENCODING              13    /* UTF-8 / ASCII 校验失败 */
#define KF_ERR_NOT_READY             20    /* 非 READY 态触发 GO */
#define KF_ERR_KEYSEQ_BUSY           21    /* 键序执行中重复触发 */
#define KF_ERR_DISK_WRITE            30    /* 写盘失败 */
#define KF_ERR_BLE_DISCONNECTED      40    /* BLE 断连 */
#define KF_ERR_STA_NOT_CONNECTED     41    /* STA 未连接 */
#define KF_ERR_TOKEN_AUTH            50    /* token 鉴权失败 */
#define KF_ERR_UNKNOWN               90    /* 未知错误 */

#endif /* KF_EVENT_CODES_H */
