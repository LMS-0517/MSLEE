package com.mslee.galaxyvoice.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** 지금 인터넷에 연결되어 있는지(요금 없는 확인). 알 수 없으면 null. */
object Net {
    fun online(context: Context): Boolean? = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            cm == null -> null
            caps == null -> false
            else -> caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    } catch (e: Exception) {
        null
    }
}
