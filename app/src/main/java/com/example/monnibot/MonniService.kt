package com.example.monnibot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.math.abs

class MonniService : AccessibilityService() {

    companion object {
        @Volatile var instance: MonniService? = null
        @Volatile var running = false
        @Volatile var diag = ""
        val log = ConcurrentLinkedDeque<String>()
        const val PREFS = "monni"
        const val KEY_TOP = "top"
        val DEFAULT_TOP = listOf("Mole Mika", "Gnome Greta", "Penguin Polar", "Goat Gia", "Snail Sunny")
        private val BADGE = Regex("^[CcСс]\\d+$")
        private val LV = Regex("^Lv\\s*\\d+")

        fun note(s: String) {
            val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            log.addLast("$t $s")
            while (log.size > 30) log.pollFirst()
        }
    }

    data class T(val text: String, val r: Rect, val info: AccessibilityNodeInfo) {
        val cx: Int
            get() = r.centerX()
        val cy: Int
            get() = r.centerY()
    }

    private enum class State { IDLE, WAIT_DIALOG_1, WAIT_CLOSE, WAIT_CARD, WAIT_DIALOG_2, COOLDOWN }

    private val handler = Handler(Looper.getMainLooper())
    private var state = State.IDLE
    private var since = 0L
    private var sleeper = ""
    private var substitute = ""
    private var scrollTries = 0
    private var scrollForward = true
    private var endHits = 0

    // «долг»: топовый, которого нужно вернуть, и запасной, который стоит на его месте
    private var owedSleeper = ""
    private var owedSub = ""
    private var owedTries = 0

    private val ticker = object : Runnable {
        override fun run() {
            try {
                if (running) step()
            } catch (e: Exception) {
                note("ошибка: ${e.javaClass.simpleName}")
            }
            handler.postDelayed(this, if (state == State.IDLE) 700L else 250L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        note("служба подключена")
    }

    override fun onAccessibil
