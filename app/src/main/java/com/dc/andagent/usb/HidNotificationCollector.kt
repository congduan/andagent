package com.dc.andagent.usb

/**
 * R159：HID 通知收集器（纯 JVM，无 Android 依赖）。
 *
 * 不变式：
 * 1. `collecting` 检查、maxReports 上限判断与条目追加在同一临界区；
 * 2. `stopAndSnapshot()` 在同一临界区关闭收集并拷贝快照，因此 stop 前已接受的条目全部进入快照，
 *    stop 之后的 offer 被忽略；
 * 3. acceptedCount 始终等于快照大小（且 <= maxReports），reachedLimit 与追加判定共用同一临界区。
 *
 * start() 语义：未在收集时清空上一窗口的条目并开始收集，返回 true；
 * 已在收集时为空操作，保留当前条目，返回 false。
 */
class HidNotificationCollector<T>(private val maxReports: Int) {
    init {
        require(maxReports >= 1) { "maxReports must be >= 1" }
    }

    private val lock = Any()
    private var collecting = false
    private val records = ArrayList<T>()

    val acceptedCount: Int get() = synchronized(lock) { records.size }
    val isCollecting: Boolean get() = synchronized(lock) { collecting }
    val reachedLimit: Boolean get() = synchronized(lock) { records.size >= maxReports }

    fun start(): Boolean = synchronized(lock) {
        if (collecting) return false
        records.clear()
        collecting = true
        true
    }

    /** 原子地检查 collecting 与上限并追加；返回 true 表示已接收。 */
    fun offer(item: T): Boolean = synchronized(lock) {
        if (!collecting) return false
        if (records.size >= maxReports) return false
        records.add(item)
        true
    }

    /** 在同一临界区关闭收集并返回已接受条目的拷贝快照；重复调用返回同一批条目的拷贝。 */
    fun stopAndSnapshot(): List<T> = synchronized(lock) {
        collecting = false
        records.toList()
    }
}
