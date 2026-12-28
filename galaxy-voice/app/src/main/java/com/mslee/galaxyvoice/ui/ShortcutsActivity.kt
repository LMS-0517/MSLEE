package com.mslee.galaxyvoice.ui

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.core.agent.Shortcut
import com.mslee.galaxyvoice.core.agent.Shortcuts
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.databinding.ActivityShortcutsBinding
import com.mslee.galaxyvoice.databinding.ItemLogBinding

/** 자주 쓰는 동작(이름 붙인 명령 묶음) 등록·수정·삭제. */
class ShortcutsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityShortcutsBinding
    private lateinit var settings: AppSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShortcutsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        binding.addButton.setOnClickListener { edit(null) }
        refresh()
    }

    private fun refresh() {
        val all = settings.shortcuts
        binding.empty.visibility = if (all.isEmpty()) View.VISIBLE else View.GONE
        binding.list.removeAllViews()
        all.forEachIndexed { i, s ->
            val row = ItemLogBinding.inflate(layoutInflater, binding.list, false)
            row.line1.text = s.name
            row.line2.text = s.steps.joinToString(" → ")
            row.root.setOnClickListener { edit(i) }
            binding.list.addView(row.root)
        }
    }

    /** @param index 고칠 동작의 순서. null이면 새로 만든다. */
    private fun edit(index: Int?) {
        val all = settings.shortcuts
        val current = index?.let { all.getOrNull(it) }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val name = EditText(this).apply {
            hint = "이름 (예: 출근)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(current?.name.orEmpty())
        }
        val steps = EditText(this).apply {
            hint = "명령을 한 줄에 하나씩\n예:\n카톡 열어\n볼륨 올려"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            setText(current?.steps?.joinToString("\n").orEmpty())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(name)
            addView(steps)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (current == null) "새 동작" else "동작 고치기")
            .setView(box)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
            .apply {
                if (index != null) {
                    setNeutralButton("삭제") { _, _ ->
                        settings.shortcuts = all.filterIndexed { i, _ -> i != index }
                        refresh()
                    }
                }
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val lines = steps.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                val others = all.filterIndexed { i, _ -> i != index }
                val problem = Shortcuts.problem(name.text.toString(), lines, others)
                if (problem != null) {
                    Ui.toast(this, problem)
                    return@setOnClickListener
                }
                val saved = Shortcut(name.text.toString().trim(), lines)
                settings.shortcuts = if (index == null) all + saved else all.mapIndexed { i, s -> if (i == index) saved else s }
                dialog.dismiss()
                refresh()
            }
        }
        dialog.show()
    }
}
