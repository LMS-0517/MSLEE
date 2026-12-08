package com.mslee.galaxyvoice.ui

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mslee.galaxyvoice.service.VoiceAccessibilityService

/** 빠른 설정(알림창 위쪽 버튼 모음)에 넣는 '갤럭시' 타일. 누르면 듣기 시작, 일하는 중이면 정지. */
class VoiceTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = if (VoiceAccessibilityService.instance?.controller?.busy == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val service = VoiceAccessibilityService.instance
        if (service == null) {
            openSetup()
            return
        }
        if (service.controller.busy) service.controller.stop() else service.controller.startFromShade()
    }

    /** 안드로이드 14부터는 PendingIntent로만 열 수 있고, 그 전 버전에는 Intent 방식만 있다. */
    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openSetup() {
        val intent = Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            // 잠금 화면 등에서 열 수 없는 경우
        }
    }
}
