package com.personal.rc.protocol.frame

object FrameConstants {
    const val MAGIC_BYTE_0: Byte = 0x52 // 'R'
    const val MAGIC_BYTE_1: Byte = 0x43 // 'C'
    const val CURRENT_VERSION: Byte = 0x01

    const val HEADER_SIZE_BYTES = 24
    const val MAX_CONTROL_PAYLOAD_SIZE = 64 * 1024 // 64 KB
    const val MAX_MEDIA_PAYLOAD_SIZE = 2 * 1024 * 1024 // 2 MB

    // Bitflags
    const val FLAG_ENCRYPTED: Short = 0x0001
    const val FLAG_COMPRESSED: Short = 0x0002
    const val FLAG_HANDSHAKE: Short = 0x0004
    const val FLAG_EMERGENCY: Short = 0x0008

    // Message Categories
    const val CATEGORY_PAIRING: Byte = 0x01
    const val CATEGORY_AUTH: Byte = 0x02
    const val CATEGORY_HEARTBEAT: Byte = 0x03
    const val CATEGORY_CONTROL: Byte = 0x04
    const val CATEGORY_SCREEN: Byte = 0x05
    const val CATEGORY_MEDIA: Byte = 0x06
    const val CATEGORY_FILE: Byte = 0x07
    const val CATEGORY_SYSTEM: Byte = 0x08
    const val CATEGORY_KILL: Byte = 0x09
    const val CATEGORY_AUDIO: Byte = 0x0A
    const val CATEGORY_CLOSE: Byte = 0x0F

    // Message Types
    const val TYPE_PAIR_REQUEST: Byte = 0x01
    const val TYPE_PAIR_RESPONSE: Byte = 0x02
    const val TYPE_PAIR_CONFIRM: Byte = 0x03
    const val TYPE_PAIR_COMPLETE: Byte = 0x04

    const val TYPE_AUTH_HANDSHAKE: Byte = 0x01
    const val TYPE_AUTH_HANDSHAKE_INIT: Byte = 0x01
    const val TYPE_AUTH_HANDSHAKE_RESP: Byte = 0x02
    const val TYPE_REKEY_REQUEST: Byte = 0x03
    const val TYPE_REKEY_RESPONSE: Byte = 0x04
    const val TYPE_TRANSPORT_ERROR: Byte = 0x05

    const val TYPE_HEARTBEAT_PING: Byte = 0x01
    const val TYPE_HEARTBEAT_PONG: Byte = 0x02

    const val TYPE_CONTROL_TAP: Byte = 0x01
    const val TYPE_CONTROL_SWIPE: Byte = 0x02
    const val TYPE_CONTROL_KEY: Byte = 0x03
    const val TYPE_CONTROL_TEXT: Byte = 0x04
    const val TYPE_CONTROL_GLOBAL_ACTION: Byte = 0x05
    const val TYPE_CONTROL_MODE: Byte = 0x06

    const val TYPE_SCREEN_CONFIG: Byte = 0x01
    const val TYPE_SCREEN_FRAME: Byte = 0x02
    const val TYPE_SCREEN_CONTROL: Byte = 0x03
    const val TYPE_RECORDING_STATE: Byte = 0x04
    const val TYPE_REVOKE_CAST: Byte = 0x05

    const val TYPE_AUDIO_CONTROL: Byte = 0x01
    const val TYPE_AUDIO_FRAME: Byte = 0x02

    const val TYPE_KILL_REQUEST: Byte = 0x01
    const val TYPE_KILL_CONFIRM: Byte = 0x02

    const val TYPE_SESSION_CLOSE: Byte = 0x01

    // Transport Error Codes
    const val ERR_CODE_AUTH_FAILED: Int = 1
    const val ERR_CODE_REPLAY_DETECTED: Int = 2
    const val ERR_CODE_INVALID_FRAME: Int = 3
    const val ERR_CODE_UNSUPPORTED_VERSION: Int = 4
    const val ERR_CODE_TIMEOUT: Int = 5
    const val ERR_CODE_RATE_LIMITED: Int = 6
    const val ERR_CODE_UNAUTHORIZED_PEER: Int = 7
    const val ERR_CODE_MESSAGE_TOO_LARGE: Int = 8
    const val ERR_CODE_INVALID_STATE: Int = 9
    const val ERR_CODE_UNAUTHORIZED_MESSAGE_TYPE: Int = 10
}
