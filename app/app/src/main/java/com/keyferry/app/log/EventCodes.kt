package com.keyferry.app.log

/**
 * 事件码与错误码逐字取自 docs/协议规范.md §6 / §7，是三端唯一契约。
 * 与固件 event_codes.h 数值必须一致；改这里前先改契约，切勿在业务代码写魔法数字。
 */
object EventCodes {
    // USB
    const val USB_ENUMERATED = 1000
    const val USB_SOF_ACTIVE = 1001
    const val USB_SUSPEND = 1002
    const val USB_REMOVED = 1003

    // 链路
    const val BLE_CONNECTED = 2000
    const val BLE_DISCONNECTED = 2001
    const val LINK_SWITCH = 2004
    const val LINK_FAILED = 2005
    const val WIFI_CRED_OK = 2100
    const val WIFI_CRED_FAIL = 2101
    const val STA_GOT_IP = 2102
    const val STA_LOST = 2103

    // 内容帧
    const val FRAME_RECEIVED = 3000
    const val REJECT_TOO_LONG = 3001
    const val REJECT_SEQ = 3002
    const val DISK_WRITE_OK = 3003
    const val ENTER_READY = 3004
    const val DISK_WRITE_FAIL = 3005

    // 键序
    const val KEYSEQ_START = 4000
    const val KEYSEQ_STEP_FAIL = 4001
    const val KEYSEQ_DONE = 4002
    const val KEYSEQ_ABORT = 4003
    const val KEYSEQ_USER_CANCEL = 4004
    const val GO_REJECT_NOT_READY = 4005

    // 设置 / 常用文本 / 兜底
    const val CFG_CHANGED = 5000
    const val MACRO_SYNC = 5001
    const val CLEAR_CLIP = 5002
    const val MOUSE_FALLBACK = 5003

    // 日志
    const val LOG_EXPORT = 6000
    const val LOG_CLEAR = 6001

    // OTA
    const val OTA_BEGIN = 7000
    const val OTA_OK = 7001
    const val OTA_FAIL = 7002
    const val OTA_ROLLBACK = 7003

    // 权限 / 通用
    const val PERMISSION_DENIED = 8000
    const val PERMISSION_GUIDE = 8001
    const val GENERIC_ERROR = 9000
}

/** §7 错误码（STATUS.err） */
object ErrorCodes {
    const val NONE = 0
    const val TOO_LONG = 10
    const val SEQ_NOT_INC = 11
    const val LEN_MISMATCH = 12
    const val ENCODING = 13
    const val NOT_READY = 20
    const val KEYSEQ_BUSY = 21
    const val DISK_WRITE = 30
    const val BLE_DISCONNECTED = 40
    const val STA_NOT_CONNECTED = 41
    const val MDNS_UNAVAILABLE = 42
    const val TOKEN_AUTH = 50
    const val UNKNOWN = 90
}
