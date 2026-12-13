// ============================================================
// MtkPort.kt — MTK 协议端口抽象层
// 对应 Rust: core/src/port/
// ============================================================
package com.fastbootunlock.mtk

import java.io.IOException

/** 连接类型 */
enum class ConnectionType {
    BROM,        // 0e8d:0003 BootROM
    PRELOADER,   // 0e8d:2000 Preloader
}

/** 超时常量（毫秒），对应 Rust MAX_TIMEOUT/MIN_TIMEOUT */
object MtkTimeouts {
    const val MAX_TIMEOUT = 5000L    // 正常操作
    const val MIN_TIMEOUT = 100L     // 快速操作
    const val DRAIN_TIMEOUT = 50L    // 排空缓冲
}

/**
 * 端口抽象（对应 Rust 的 MtkPort trait）
 * 实现类: AndroidUsbPort（真机）/ MockPort（测试）
 */
interface MtkPort {
    val connectionType: ConnectionType

    @Throws(IOException::class)
    fun write(data: ByteArray)

    @Throws(IOException::class)
    fun readExact(size: Int): ByteArray

    /** 读一个字节，超时返回 null */
    fun readByteOrNull(): Byte?

    @Throws(IOException::class)
    fun writeByte(b: Byte)

    fun setTimeout(ms: Long)

    fun flush()

    @Throws(IOException::class)
    fun close()
}
