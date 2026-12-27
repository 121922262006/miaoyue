package com.dsh.comic.source

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * 下载链路的网络类型判定（A-03）。
 *
 * 口径：仅**活动网络**带 Wi-Fi 传输且**不是** VPN 叠蜂窝（同时带 CELLULAR 传输）才算 Wi-Fi；
 * 读取系统能力失败按「不是 Wi-Fi」处理（fail-closed），仅 Wi-Fi 开关打开时宁可等待也不偷跑流量。
 *
 * 放在 source 区：core 不引 `ConnectivityManager`。
 */
object DownloadNet {

    fun isWifi(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } catch (_: Throwable) {
            false
        }
    }
}