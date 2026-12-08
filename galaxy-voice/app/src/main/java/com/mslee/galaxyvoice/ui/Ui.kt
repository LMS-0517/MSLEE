package com.mslee.galaxyvoice.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.BuildConfig
import com.mslee.galaxyvoice.data.SecureStore
import java.io.File

/** 화면들이 같이 쓰는 작은 도구. */
object Ui {
    /** 상태 표시줄·내비게이션 바·키보드에 내용이 가리지 않게 여백을 준다. */
    fun applyInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = maxOf(bars.bottom, keyboard.bottom))
            insets
        }
    }

    fun toast(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }

    /** 문제를 알릴 때 같이 보내는 기기 정보. 개인을 알아볼 수 있는 값은 넣지 않는다. */
    fun deviceLine(): String =
        "갤럭시 앱 ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /** 긴 글도 안전하게 보낼 수 있도록 글 파일로 만들어 공유한다. */
    fun shareText(activity: Activity, fileName: String, text: String) {
        try {
            val dir = File(activity.cacheDir, "share").apply { mkdirs() }
            val file = File(dir, fileName)
            file.writeText(text)
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "갤럭시 기록")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(Intent.createChooser(send, "기록 보내기"))
        } catch (e: Exception) {
            toast(activity, "공유할 수 없습니다: ${e.javaClass.simpleName}")
        }
    }

    /** API 키 입력창. 키는 폰 안에 암호화해 저장하고, 화면에 다시 보여 주지 않는다. */
    fun askApiKey(activity: Activity, secure: SecureStore, onSaved: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "sk-ant-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val margin = (20 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply {
            setPadding(margin, margin / 2, margin, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Claude API 키")
            .setMessage(
                "Claude Console(platform.claude.com)에서 만든 키를 붙여 넣어 주세요. " +
                    "키는 이 폰에만 암호화해 저장하고, Claude 서버로 요청을 보낼 때만 씁니다.",
            )
            .setView(box)
            .setPositiveButton("저장") { _, _ ->
                val key = input.text.toString().trim()
                when {
                    key.isEmpty() -> toast(activity, "키가 비어 있어 저장하지 않았습니다.")
                    !secure.saveApiKey(key) -> toast(activity, "키를 저장하지 못했습니다. 다시 시도해 주세요.")
                    else -> {
                        if (!key.startsWith("sk-ant-")) toast(activity, "저장했습니다. 다만 Claude 키는 보통 sk-ant- 로 시작합니다.")
                        onSaved()
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
