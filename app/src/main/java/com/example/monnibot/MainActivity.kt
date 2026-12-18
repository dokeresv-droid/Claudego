package com.example.monnibot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var names: EditText
    private lateinit var status: TextView
    private var page = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(MonniService.PREFS, Context.MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun label(t: String) = TextView(this).apply { text = t; textSize = 15f }
        fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            setOnClickListener { onClick() }
        }

        names = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            setText(prefs.getString(MonniService.KEY_TOP, null) ?: MonniService.DEFAULT_TOP.joinToString("\n"))
        }
        status = TextView(this).apply { textSize = 13f }

        col.addView(label("Топ-5 монни (по одному имени в строке, точно как в игре):"))
        col.addView(names)
        col.addView(btn("1. Включить службу доступности") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(btn("2. Проверить экран игры (через 5 сек)") {
            save()
            status.text = "Переключись в игру на экран «Пассив». Проверка через 5 секунд…"
            Handler(Looper.getMainLooper()).postDelayed({
                val svc = MonniService.instance
                if (svc == null) MonniService.diag = "Служба доступности не включена."
                else svc.diagnose()
            }, 5000)
        })
        col.addView(btn("Показать результат / журнал") {
            page = 0
            show()
        })
        col.addView(btn("Журнал: раньше") {
            page++
            show()
        })
        col.addView(btn("3. СТАРТ") {
            save()
            if (MonniService.instance == null) {
                status.text = "Сначала включи службу доступности (кнопка 1)."
            } else {
                MonniService.running = true
                status.text = "Работает. Открой игру на экране «Пассив» и оставь экран включённым."
            }
        })
        col.addView(btn("3б. СТАРТ: запомнить 5 в слотах") {
            if (MonniService.instance == null) {
                status.text = "Сначала включи службу доступности (кнопка 1)."
            } else {
                MonniService.captureTop = true
                MonniService.running = true
                status.text = "Открой игру на экране «Пассив» (видны все 5 карточек). Бот запомнит их как топ."
            }
        })
        col.addView(btn("СТОП") {
            MonniService.running = false
            MonniService.captureTop = false
            status.text = "Остановлено."
        })
        col.addView(status)
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        val saved = getSharedPreferences(MonniService.PREFS, Context.MODE_PRIVATE)
            .getString(MonniService.KEY_TOP, null)
        if (saved != null) names.setText(saved)
    }

    private fun save() {
        getSharedPreferences(MonniService.PREFS, Context.MODE_PRIVATE)
            .edit().putString(MonniService.KEY_TOP, names.text.toString()).apply()
    }

    private fun show() {
        val saved = getSharedPreferences(MonniService.PREFS, Context.MODE_PRIVATE)
            .getString("log", "") ?: ""
        val lines = saved.lines().filter { it.isNotEmpty() }
        val size = 150
        val end = (lines.size - page * size).coerceAtLeast(0)
        val start = (end - size).coerceAtLeast(0)
        val chunk = lines.subList(start, end).joinToString("\n")
        status.text = "Статус: " + (if (MonniService.running) "работает" else "остановлен") +
            "\n\n" + MonniService.diag +
            "\n--- журнал (записи ${start + 1}-$end из ${lines.size}):\n" + chunk
    }
}
