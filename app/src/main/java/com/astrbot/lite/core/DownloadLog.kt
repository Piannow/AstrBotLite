package com.astrbot.lite.core

import java.util.concurrent.ConcurrentHashMap

/**
 * 统一下载进度日志（1.7.433）。
 *
 * 背景：插件包 / 市场 JSON / 图标等下载以前只有界面进度或完全没有日志，
 * 出问题时只能看到「开始」和「结束」。这里给所有走 Kotlin 的下载提供
 * 约 1 秒一条的进度日志（已下载/总量、百分比、实时速度），
 * 便于在「运行日志」里判断下载是否卡住、速度是否异常。
 *
 * 说明：Python 插件内部的下载（如 jmcomic 的图片）由插件自己打日志，
 * 这里不接管——避免同一批下载出现两套进度。
 */
object DownloadLog {

    private val lastAt = ConcurrentHashMap<String, Long>()
    private val lastBytes = ConcurrentHashMap<String, Long>()

    /** 开始一个下载任务（重置该 tag 的节流与速度基准） */
    fun start(tag: String) {
        lastAt[tag] = System.currentTimeMillis()
        lastBytes[tag] = 0L
    }

    /**
     * 进度回调：内部按 ~1 秒节流，收尾（done >= total）必打一条。
     * total <= 0 表示服务器没给长度。
     */
    fun progress(tag: String, done: Long, total: Long) {
        val now = System.currentTimeMillis()
        val prevAt = lastAt[tag] ?: 0L
        val finished = total > 0 && done >= total
        if (!finished && prevAt > 0 && now - prevAt < 1000) return
        val prevBytes = lastBytes[tag] ?: 0L
        lastAt[tag] = now
        lastBytes[tag] = done

        val secs = if (prevAt > 0) (now - prevAt) / 1000.0 else 0.0
        val speed = if (secs > 0.2) ((done - prevBytes) / 1024.0 / secs).toLong() else 0L
        val amount = if (total > 0) {
            "${kb(done)}/${kb(total)}KB (${done * 100 / total}%)"
        } else {
            "${kb(done)}KB"
        }
        val sp = if (speed > 0) "  ${speed}KB/s" else ""
        Logs.info("[下载] $tag  $amount$sp")

        if (finished) {
            lastAt.remove(tag)
            lastBytes.remove(tag)
        }
    }

    /** 收尾：清掉节流状态并打一条总耗时/平均速度 */
    fun finish(tag: String, bytes: Long, costMs: Long) {
        lastAt.remove(tag)
        lastBytes.remove(tag)
        val secs = (costMs / 1000.0).coerceAtLeast(0.001)
        val avg = (bytes / 1024.0 / secs).toLong()
        Logs.info("[下载] $tag  完成 ${kb(bytes)}KB，用时 ${"%.1f".format(secs)}s，均速 ${avg}KB/s")
    }

    /** 失败收尾：清状态并记原因 */
    fun fail(tag: String, reason: String) {
        lastAt.remove(tag)
        lastBytes.remove(tag)
        Logs.warn("[下载] $tag  失败：$reason")
    }

    private fun kb(b: Long): Long = b / 1024
}
