package com.astrbot.lite.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 时间日期感知：把「当前真实日期时间」注入每一次模型请求。
 *
 * 由 always（总是触发）型插件在 [PluginManager.alwaysInstructions] 中调用，因此每条消息都会
 * 重新取一次当前时间，不存在缓存过期问题。配置项 timezone 留空时跟随设备时区。
 */
object ClockPlugin {
    fun instruction(cfg: List<PluginConfigField>): String {
        val tzId = cfg.firstOrNull { it.key == "timezone" }?.value?.trim().orEmpty()
        val tz = if (tzId.isBlank()) TimeZone.getDefault() else TimeZone.getTimeZone(tzId)
        val now = Date()
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply { timeZone = tz }.format(now)
        val weekday = SimpleDateFormat("EEEE", Locale.CHINA).apply { timeZone = tz }.format(now)
        val zone = tz.getDisplayName(false, TimeZone.SHORT)
        return "【当前真实时间】现在是 $dateTime $weekday（时区 $zone）。" +
            "用户说到「今天/明天/昨天/现在/刚才/多久没聊」等相对时间时，一律以这个真实时间为基准推算；" +
            "这是真实世界的时间，不要解释这条信息的来源，也不用把它复述出来。"
    }
}
