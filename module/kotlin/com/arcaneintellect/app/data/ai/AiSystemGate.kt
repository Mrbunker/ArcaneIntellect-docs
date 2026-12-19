package com.arcaneintellect.app.data.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * 电量 / 网络 / 温控门槛（设计稿 §8.4）。
 *
 * 只约束「后台自动 ASR」与下载策略；用户主动点击的识别与当前可见内容的翻译不受电量限制，
 * 只有内存与 SEVERE 温控会拦。
 */
object AiSystemGate {

    fun isWifiConnected(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    fun isCharging(context: Context): Boolean = runCatching {
        val bm = context.applicationContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        bm?.isCharging == true
    }.getOrDefault(false)

    fun batteryPercent(context: Context): Int = runCatching {
        val bm = context.applicationContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return 100
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).let {
            if (it in 0..100) it else 100
        }
    }.getOrDefault(100)

    fun isPowerSave(context: Context): Boolean = runCatching {
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isPowerSaveMode == true
    }.getOrDefault(false)

    /** 0..4+（NONE / SLIGHT / MODERATE / SEVERE / CRITICAL / EMERGENCY / SHUTDOWN） */
    fun thermalStatus(context: Context): Int = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.currentThermalStatus ?: 0
    }.getOrDefault(0)

    /** 自动 ASR 的全部门槛（用户手动点击不受限） */
    fun autoAsrAllowed(context: Context, wifiOnly: Boolean): Boolean {
        if (wifiOnly && !isWifiConnected(context)) return false
        if (isPowerSave(context)) return false
        if (!isCharging(context) && batteryPercent(context) < 20) return false
        if (thermalStatus(context) >= 4) return false
        return true
    }

    /** 后台推理可用的线程数：热状态 MODERATE 以上降到 2（设计稿 §8.2） */
    fun inferenceThreads(context: Context, cores: Int = Runtime.getRuntime().availableProcessors()): Int {
        val base = minOf(4, cores.coerceAtLeast(1))
        return if (thermalStatus(context) >= 3) minOf(2, base) else base
    }
}
