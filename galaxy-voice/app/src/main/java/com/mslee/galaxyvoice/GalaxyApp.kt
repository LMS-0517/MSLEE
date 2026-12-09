package com.mslee.galaxyvoice

import android.app.Application
import com.mslee.galaxyvoice.data.ExitLog

/** 앱이 오류로 꺼질 때 그 내용을 남기도록, 무엇보다 먼저 오류 기록기를 단다. */
class GalaxyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ExitLog.installCrashRecorder(this)
    }
}
