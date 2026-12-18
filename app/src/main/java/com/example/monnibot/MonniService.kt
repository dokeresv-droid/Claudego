package com.example.monnibot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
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
        @Volatile var appCtx: android.content.Context? = null
        val log = ConcurrentLinkedDeque<String>()
        const val PREFS = "monni"
        const val KEY_TOP = "top3"
        val DEFAULT_TOP = listOf("Penguin Polar", "Goat Gia", "Yarnling Yvette", "Monkey Maru", "Moose Marigold")
        @Volatile var captureTop = false
        private val BADGE = Regex("^[CcСс]\\d+$")
        private val LV = Regex("^Lv\\s*\\d+")
        private val NAME = Regex("^[A-Za-z][A-Za-z'’-]*( [A-Za-z][A-Za-z'’-]*)+$")

        fun note(s: String) {
            val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            log.addLast("$t $s")
            while (log.size > 3000) log.pollFirst()
            try {
                appCtx?.getSharedPreferences(PREFS, 0)?.edit()
                    ?.putString("log", log.joinToString("\n"))?.apply()
            } catch (e: Exception) {
            }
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

    // «долг»: топовый, которого нужно вернуть, и запасной, который стоит на его месте
    private var owedSleeper = ""
    private var owedSub = ""
    private var owedTries = 0

    // окно с монетами
    private var popupAt = 0L

    // сезоны монни и вкладки «Сезон 1/2» в окне замены
    private val seasonOf = HashMap<String, Int>()
    private var tabInit = false
    private var tabAt = 0L
    private var triedMask = 0
    private var lastCaptureNote = 0L
    private var captureStart = 0L
    private val skipLog = HashMap<String, Long>()

    // возврат на рабочий экран
    private var lastTapAt = 0L
    private var offSince = 0L
    private var recoverTries = 0
    private var recoverAt = 0L
    private var pausedUntil = 0L
    private var foreignTries = 0
    private var foreignAt = 0L
    private var foreignSince = 0L
    private var healAt = 0L
    private var lastBackAt = 0L
    private var healFails = 0

    // поиск в списке запасных
    private val seenNames = LinkedHashSet<String>()
    private var method = 0
    private var everMoved = false
    private var scrAt = 0L
    private var scrSig = ""
    private var scrNoChange = 0
    private var scrForward = true
    private var scrTurned = false

    private val closeWords = listOf(
        "закрыть", "close", "пропустить", "skip", "skip ad", "close ad",
        "пропустить рекламу", "закрыть рекламу", "x", "х", "✕", "✖", "×"
    )

    private val gcb = object : AccessibilityService.GestureResultCallback() {
        override fun onCancelled(gestureDescription: GestureDescription?) {
            note("жест отменён системой")
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            try {
                if (running) step()
            } catch (e: Exception) {
                note("ошибка: ${e.javaClass.simpleName}")
            }
            handler.postDelayed(this, if (state == State.IDLE) 400L else 150L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        appCtx = applicationContext
        if (log.isEmpty()) {
            val saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString("log", null)
            saved?.lines()?.filter { it.isNotEmpty() }?.forEach { log.addLast(it) }
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        note("служба подключена")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        instance = null
        super.onDestroy()
    }

    // ---------- helpers ----------

    private fun setState(s: State) {
        state = s
        since = SystemClock.uptimeMillis()
        scrollTries = 0
        tabInit = false
        triedMask = 0
    }

    private fun topNames(): List<String> {
        val raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TOP, null)
        val list = raw?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return if (list.isEmpty()) DEFAULT_TOP else list
    }

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<T> = mutableListOf()): MutableList<T> {
        if (n == null) return out
        val s = (n.text ?: n.contentDescription)?.toString()?.trim()
        if (!s.isNullOrEmpty() && n.isVisibleToUser) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (!r.isEmpty) out.add(T(s, r, n))
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), out)
        return out
    }

    private fun isBadge(s: String) = BADGE.matches(s)
    private fun isLv(s: String) = LV.containsMatchIn(s)
    private fun isReplace(s: String) = s.equals("Заменить", true)
    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun tap(x: Int, y: Int) {
        lastTapAt = SystemClock.uptimeMillis()
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
            .build()
        dispatchGesture(g, null, null)
    }

    private fun swipe(x: Int, y1: Int, y2: Int) {
        val p = Path().apply {
            moveTo(x.toFloat(), y1.toFloat())
            lineTo(x.toFloat(), y2.toFloat())
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 350))
            .build()
        dispatchGesture(g, null, null)
    }

    private fun swipeList(forward: Boolean) {
        val dm = resources.displayMetrics
        val a = (dm.heightPixels * 0.72).toInt()
        val b = (dm.heightPixels * 0.52).toInt()
        if (forward) swipe(dm.widthPixels / 2, a, b) else swipe(dm.widthPixels / 2, b, a)
    }

    private fun gestureSwipe(x: Int, y1: Int, y2: Int, dur: Long, steps: Int): Boolean {
        val p = Path()
        p.moveTo(x.toFloat(), y1.toFloat())
        for (i in 1..steps) {
            val y = y1 + (y2 - y1) * i / steps
            p.lineTo(x.toFloat(), y.toFloat())
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, dur))
            .build()
        return dispatchGesture(g, gcb, null)
    }

    // null = прокручиваемый список не найден, true/false = результат прокрутки
    private fun scrollList(scope: List<T>, forward: Boolean): Boolean? {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        for (lv in scope.filter { isLv(it.text) }) {
            var cur: AccessibilityNodeInfo? = lv.info
            var depth = 0
            while (cur != null && depth < 10) {
                if (cur.isScrollable ||
                    cur.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                ) {
                    return cur.performAction(action)
                }
                cur = cur.parent
                depth++
            }
        }
        return null
    }

    private fun findScrollers(n: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (n == null) return
        val can = n.isScrollable || n.actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        if (can) out.add(n)
        for (i in 0 until n.childCount) findScrollers(n.getChild(i), out)
    }

    // Ограничивает поиск областью окна «Кто заменит ...»
    private fun dialogScope(title: T, all: List<T>): List<T> {
        var cur: AccessibilityNodeInfo? = title.info.parent
        var best: List<T>? = null
        var guard = 0
        while (cur != null && guard < 12) {
            guard++
            val d = collect(cur)
            if (d.any { isReplace(it.text) }) break
            if (d.count { isLv(it.text) } >= 2) best = d
            cur = cur.parent
        }
        return best ?: all
    }

    private fun nameAbove(scope: List<T>, lv: T): T? =
        scope.filter {
            !isLv(it.text) && !isBadge(it.text) && !it.text.contains("Lv ") && NAME.matches(it.text) &&
                abs(it.r.left - lv.r.left) < 60 &&
                (lv.cy - it.cy) in 15..140
        }.maxByOrNull { it.cy }

    private fun nameOfRow(all: List<T>, rep: T): T? =
        all.filter {
            abs(it.cy - rep.cy) < 45 && it.cx < rep.cx &&
                !isBadge(it.text) && !isReplace(it.text) && NAME.matches(it.text)
        }.minByOrNull { it.r.left }

    // ---------- main loop ----------

    private fun step() {
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg != "io.playout") {
            leaveForeign(root, pkg)
            return
        }
        foreignTries = 0
        foreignSince = 0L
        val now = SystemClock.uptimeMillis()
        val all = collect(root)
        val title = all.firstOrNull { it.text.startsWith("Кто заменит") }
        val keep = all.firstOrNull { it.text.startsWith("Копить дальше", true) }
        if (keep != null) {
            if (now - popupAt > 1500) {
                popupAt = now
                note("закрыл окно с монетами")
                tap(keep.cx, keep.cy)
            }
            return
        }
        if (state != State.IDLE) {
            val waitingDialog = state == State.WAIT_DIALOG_1 || state == State.WAIT_DIALOG_2
            val limit = if ((waitingDialog && title == null) || state == State.WAIT_CARD) 10000L else 60000L
            if (now - since > limit) {
                note("тайм-аут ($state), сброс")
                setState(State.IDLE)
                return
            }
        }
        when (state) {
            State.IDLE -> idle(all, title)
            State.WAIT_DIALOG_1 -> pickSubstitute(all, title)
            State.WAIT_CLOSE -> if (title == null) setState(State.WAIT_CARD)
            State.WAIT_CARD -> openBack(all)
            State.WAIT_DIALOG_2 -> pickSleeper(all, title)
            State.COOLDOWN -> if (now - since > 500) setState(State.IDLE)
        }
    }

    private fun idle(all: List<T>, title: T?) {
        if (title != null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            note("закрыл лишнее окно")
            return
        }
        val reps = all.filter { isReplace(it.text) }
        if (reps.isEmpty()) {
            recover(all)
            return
        }
        offSince = 0L
        recoverTries = 0
        learnSeasons(all, reps)
        if (!captureTop) captureStart = 0L
        if (captureTop) {
            if (captureStart == 0L) captureStart = SystemClock.uptimeMillis()
            val rows = reps.mapNotNull { r -> nameOfRow(all, r)?.let { Pair(r.cy, it.text) } }
                .sortedBy { it.first }
                .distinctBy { it.second.lowercase() }
            if (rows.size >= 5) {
                val names5 = rows.take(5).map { it.second }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_TOP, names5.joinToString("\n")).apply()
                captureTop = false
                captureStart = 0L
                owedSleeper = ""
                owedSub = ""
                note("топ запомнен: " + names5.joinToString(", "))
            } else if (SystemClock.uptimeMillis() - captureStart > 60000) {
                captureTop = false
                captureStart = 0L
                note("не смог запомнить топ за минуту, работаю по списку из поля")
            } else {
                val t = SystemClock.uptimeMillis()
                if (t - lastCaptureNote > 10000) {
                    lastCaptureNote = t
                    val raw = reps.map { r ->
                        all.filter {
                            abs(it.cy - r.cy) < 45 && it.cx < r.cx &&
                                !isBadge(it.text) && !isReplace(it.text)
                        }.minByOrNull { it.r.left }?.text?.take(24) ?: "?"
                    }
                    note(
                        "вижу карточек: ${rows.size}, нужно 5; читаю: " + raw.joinToString(" | ") +
                            "; открой «Пассив» так, чтобы были видны все пять"
                    )
                }
                return
            }
        }

        // сначала доделываем незавершённый возврат топового
        if (owedSleeper.isNotEmpty()) {
            val nm = all.firstOrNull { it.text.equals(owedSub, true) }
            val rep = if (nm == null) null else
                all.firstOrNull { isReplace(it.text) && abs(it.cy - nm.cy) < 45 && it.cx > nm.cx }
            if (rep != null) {
                owedTries++
                if (owedTries > 6) {
                    note("не вышло вернуть $owedSleeper, отменяю")
                    owedSleeper = ""
                    owedSub = ""
                    return
                }
                sleeper = owedSleeper
                substitute = owedSub
                note("повторно возвращаю $sleeper")
                tap(rep.cx, rep.cy)
                setState(State.WAIT_DIALOG_2)
                return
            } else {
                note("не вижу $owedSub, отменяю возврат")
                owedSleeper = ""
                owedSub = ""
            }
        }

        val top = topNames()
        for (s in all.filter { it.text.equals("Спит", true) }) {
            val rep = reps.filter { it.cy < s.cy && (s.cy - it.cy) < 250 }.maxByOrNull { it.cy }
            val nmText: String
            val tapX: Int
            val tapY: Int
            if (rep != null) {
                val nm = nameOfRow(all, rep)
                if (nm == null) {
                    skipNote("«Спит» есть, но имя в строке не прочитал")
                    continue
                }
                nmText = nm.text
                tapX = rep.cx
                tapY = rep.cy - 12
            } else {
                // запасной путь: система не отдаёт «Заменить», ищем по имени и значку C1/C2
                val nm = all.filter { NAME.matches(it.text) && it.cy < s.cy && (s.cy - it.cy) < 250 }
                    .maxByOrNull { it.cy }
                val badge = if (nm == null) null else
                    all.firstOrNull { abs(it.cy - nm.cy) < 45 && isBadge(it.text) }
                if (nm == null || badge == null) {
                    skipNote(
                        "«Спит» y=${s.cy}, «Заменить» y=${reps.map { it.cy }}, " +
                            "имена y=${all.filter { NAME.matches(it.text) }.map { it.cy }}"
                    )
                    continue
                }
                skipNote("«Заменить» не отдаётся системой, жму по значку у ${nm.text}")
                nmText = nm.text
                tapX = badge.r.right + 110
                tapY = nm.cy - 12
            }
            if (top.none { it.equals(nmText, true) }) {
                skipNote("спит $nmText, его нет в списке топа")
                continue
            }
            sleeper = nmText
            note("уснул $sleeper, меняю")
            tap(tapX, tapY)
            setState(State.WAIT_DIALOG_1)
            return
        }
        healMissing(all, reps, top)
    }

    // Если в слотах стоит чужой, а одного топового нет, возвращаем его
    private fun healMissing(all: List<T>, reps: List<T>, top: List<String>) {
        val now = SystemClock.uptimeMillis()
        val rows = reps.mapNotNull { r -> nameOfRow(all, r)?.let { Pair(r, it.text) } }
            .distinctBy { it.second.lowercase() }
        val intruders = rows.filter { p -> top.none { it.equals(p.second, true) } }
        if (intruders.isEmpty()) {
            healFails = 0
            return
        }
        val seenTop = top.filter { t -> rows.any { it.second.equals(t, true) } }
        if (intruders.size != 1 || seenTop.size != top.size - 1) return
        if (now - healAt < 60000 || healFails >= 3) return
        val missing = top.firstOrNull { t -> rows.none { it.second.equals(t, true) } } ?: return
        val intruder = intruders[0]
        healAt = now
        healFails++
        sleeper = missing
        substitute = intruder.second
        owedSleeper = missing
        owedSub = intruder.second
        owedTries = 0
        note("в слотах чужой ${intruder.second}, возвращаю $missing")
        tap(intruder.first.cx, intruder.first.cy)
        setState(State.WAIT_DIALOG_2)
    }

    private fun pickSubstitute(all: List<T>, title: T?) {
        if (title == null) return
        val scope = dialogScope(title, all)
        val top = topNames()
        val cands = scope.filter { isLv(it.text) && it.cy > title.cy }.mapNotNull { lv ->
            val nm = nameAbove(scope, lv)
            if (nm == null || top.any { t -> t.equals(nm.text, true) }) null else Pair(nm, lv)
        }
        if (cands.isEmpty()) {
            if (scrollList(scope, true) == null) swipeList(true)
            return
        }
        val (nm, lv) = cands.random()
        substitute = nm.text
        owedSleeper = sleeper
        owedSub = substitute
        owedTries = 0
        note("ставлю $substitute")
        tap(lv.cx, lv.cy)
        setState(State.WAIT_CLOSE)
    }

    private fun openBack(all: List<T>) {
        val nm = all.firstOrNull { it.text.equals(substitute, true) } ?: return
        val rep = all.firstOrNull { isReplace(it.text) && abs(it.cy - nm.cy) < 45 && it.cx > nm.cx } ?: return
        tap(rep.cx, rep.cy)
        setState(State.WAIT_DIALOG_2)
    }

    private fun failReturn() {
        val first = sleeper.substringBefore(' ')
        note(
            "не нашёл $sleeper; видел ${seenNames.size} монни; похожие: " +
                seenNames.filter { it.contains(first, true) }.take(5)
        )
        setState(State.IDLE)
    }

    private fun doScroll2(m: Int, forward: Boolean, rows: List<T>, title: T): Boolean {
        val dm = resources.displayMetrics
        val yTop = rows.firstOrNull()?.cy ?: (title.cy + 400)
        val yBot = rows.lastOrNull()?.cy ?: (title.cy + 1000)
        val x = dm.widthPixels / 2
        if (m == 0) {
            val list = mutableListOf<AccessibilityNodeInfo>()
            findScrollers(rootInActiveWindow, list)
            val p = rows.firstOrNull() ?: return false
            var best: AccessibilityNodeInfo? = null
            var bestArea = Long.MAX_VALUE
            for (s in list) {
                val r = Rect()
                s.getBoundsInScreen(r)
                if (r.contains(p.cx, p.cy)) {
                    val a = r.width().toLong() * r.height().toLong()
                    if (a < bestArea) {
                        bestArea = a
                        best = s
                    }
                }
            }
            val b = best ?: return false
            val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            return b.performAction(act)
        }
        val from = if (forward) yBot else yTop
        val to = if (forward) yTop else yBot
        return when (m) {
            1 -> gestureSwipe(x, from, to, 500, 1)
            2 -> gestureSwipe(x, from, to, 250, 1)
            else -> gestureSwipe((dm.widthPixels * 0.8).toInt(), from, to, 800, 8)
        }
    }

    private fun skipNote(msg: String) {
        val t = SystemClock.uptimeMillis()
        val last = skipLog[msg] ?: 0L
        if (t - last > 60000) {
            skipLog[msg] = t
            note(msg)
        }
    }

    private fun learnSeasons(all: List<T>, reps: List<T>) {
        for (r in reps) {
            val nm = nameOfRow(all, r) ?: continue
            val b = all.firstOrNull { abs(it.cy - r.cy) < 45 && isBadge(it.text) } ?: continue
            val d = b.text.last().digitToIntOrNull() ?: continue
            seasonOf[norm(nm.text)] = d
        }
    }

    private fun tapSeasonTab(all: List<T>, title: T, n: Int): Boolean {
        val tab = all.firstOrNull { it.text.equals("Сезон $n", true) && it.cy > title.cy } ?: return false
        tap(tab.cx, tab.cy)
        triedMask = triedMask or (1 shl n)
        tabAt = SystemClock.uptimeMillis()
        return true
    }

    private fun switchSeason(all: List<T>, title: T): Boolean {
        for (n in 1..2) {
            if ((triedMask and (1 shl n)) == 0) {
                if (tapSeasonTab(all, title, n)) {
                    note("не нашёл $sleeper, открываю «Сезон $n»")
                    scrollTries = 0
                    return true
                }
            }
        }
        return false
    }

    private fun pickSleeper(all: List<T>, title: T?) {
        if (title == null) return
        if (!title.text.contains(substitute, true)) {
            note("не то окно, закрываю")
            performGlobalAction(GLOBAL_ACTION_BACK)
            setState(State.IDLE)
            return
        }
        val scope = dialogScope(title, all)
        val now = SystemClock.uptimeMillis()
        if (!tabInit) {
            val s = seasonOf[norm(sleeper)] ?: 0
            if (s in 1..2) {
                val tab = all.firstOrNull { it.text.equals("Сезон $s", true) && it.cy > title.cy }
                if (tab != null && !tab.info.isSelected) {
                    if (now - since < 600) return
                    tabInit = true
                    triedMask = 0
                    tapSeasonTab(all, title, s)
                    return
                }
                if (tab != null) triedMask = 1 shl s
            }
            tabInit = true
        }
        if (now - tabAt < 900) return
        if (scrollTries == 0) {
            seenNames.clear()
            method = 0
            everMoved = false
            scrAt = 0L
            scrSig = ""
            scrNoChange = 0
            scrForward = true
            scrTurned = false
        }
        val rows = scope.filter { isLv(it.text) && it.cy > title.cy }.sortedBy { it.cy }
        val names = rows.mapNotNull { nameAbove(scope, it)?.text }
        seenNames.addAll(names)
        val sig = names.joinToString("|")
        val want = norm(sleeper)
        val hit = scope.firstOrNull {
            it.cy > title.cy &&
                (norm(it.text) == want || (it.text.contains(",") && norm(it.text).startsWith(want)))
        }
        if (hit != null) {
            if (scrAt != 0L && now - scrAt < 450) return
            val lvRow = scope.firstOrNull {
                isLv(it.text) && abs(it.r.left - hit.r.left) < 60 && (it.cy - hit.cy) in 15..140
            }
            val target = lvRow ?: hit
            note("вернул $sleeper")
            tap(target.cx, target.cy)
            owedSleeper = ""
            owedSub = ""
            setState(State.COOLDOWN)
            return
        }

        fun issue() {
            doScroll2(method, scrForward, rows, title)
            scrAt = now
            scrSig = sig
            scrollTries++
        }

        if (scrollTries == 0) {
            note("в списке: " + names.take(6).joinToString(", "))
            issue()
            return
        }
        if (sig != scrSig) {
            if (!everMoved) note("список поехал, способ $method")
            everMoved = true
            scrNoChange = 0
            if (now - scrAt < 400) return
            issue()
            return
        }
        if (now - scrAt < 2500) return
        scrNoChange++
        if (scrNoChange < 2) {
            issue()
            return
        }
        scrNoChange = 0
        if (!everMoved) {
            note("способ $method не двигает список")
            method++
            if (method > 3) {
                if (!switchSeason(all, title)) failReturn()
                return
            }
            issue()
            return
        }
        if (!scrTurned) {
            scrTurned = true
            scrForward = false
            note("конец списка, ищу в обратную сторону")
            issue()
            return
        }
        if (!switchSeason(all, title)) failReturn()
    }

    // ---------- возврат на рабочий экран ----------

    private fun recover(all: List<T>) {
        val now = SystemClock.uptimeMillis()
        if (now < pausedUntil) return
        if (offSince == 0L) {
            offSince = now
            return
        }
        if (now - offSince < 2500) return
        if (now - recoverAt < 1800) return
        recoverAt = now
        recoverTries++
        if (recoverTries == 1) {
            note(
                "нет кнопок «Заменить»; на экране: " +
                    all.map { it.text.take(28) }.distinct().take(16).joinToString(" | ")
            )
        }
        if (recoverTries == 1 || recoverTries == 5) {
            note("кнопки без подписи: " + describeNodes(unlabeled()))
        }
        if (recoverTries > 8) {
            note("не могу вернуться на «Пассив», пауза 3 мин")
            pausedUntil = now + 180000
            recoverTries = 0
            offSince = 0L
            return
        }
        val close = all.firstOrNull { c -> closeWords.any { c.text.trim().equals(it, true) } }
        if (close != null) {
            note("жму «${close.text}»")
            tap(close.cx, close.cy)
            return
        }
        val dm = resources.displayMetrics
        val tab = all.firstOrNull { it.text.equals("Пассив", true) && it.cy > dm.heightPixels * 0.8 }
        // полноэкранная реклама: внизу нет вкладок игры; жмём безымянную кнопку в верхнем углу
        if (tab == null && recoverTries >= 3) {
            val c = cornerClickable()
            if (c != null) {
                val r = Rect()
                c.getBoundsInScreen(r)
                note("жму кнопку без подписи в углу (${r.width()}x${r.height()})")
                tap(r.centerX(), r.centerY())
                return
            }
            if (recoverTries % 2 == 1 && recoverTries >= 5) {
                // кнопка «пропустить» (▶|) в этой рекламе стоит слева сверху
                note("жму левый верхний угол вслепую")
                tap((dm.widthPixels * 0.068).toInt(), (dm.heightPixels * 0.085).toInt())
                return
            }
        }
        if (recoverTries % 3 == 1 && tab != null) {
            // вкладка «Пассив»
            tap(tab.cx, tab.cy)
        } else if (recoverTries % 3 == 2) {
            // прокрутка списка вверх
            gestureSwipe(
                dm.widthPixels / 2,
                (dm.heightPixels * 0.35).toInt(),
                (dm.heightPixels * 0.75).toInt(),
                400,
                1
            )
        } else if (recoverTries % 3 == 0 && now - lastBackAt > 300000) {
            // «Назад» не чаще раза в 5 минут: на главном экране он выходит из игры
            lastBackAt = now
            note("жму «Назад»")
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun unlabeled(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val empty = n.text.isNullOrEmpty() && n.contentDescription.isNullOrEmpty()
            if (n.isClickable && n.isVisibleToUser && empty) out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(rootInActiveWindow)
        return out
    }

    private fun describeNodes(list: List<AccessibilityNodeInfo>): String {
        if (list.isEmpty()) return "нет"
        return list.take(8).joinToString("; ") { n ->
            val r = Rect()
            n.getBoundsInScreen(r)
            "${r.width()}x${r.height()}@${r.centerX()},${r.centerY()}"
        }
    }

    private fun cornerClickable(): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        var best: AccessibilityNodeInfo? = null
        var bestD = Int.MAX_VALUE
        for (n in unlabeled()) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.width() !in 24..260 || r.height() !in 24..260) continue
            if (r.centerY() > dm.heightPixels * 0.2) continue
            val dx = minOf(r.centerX(), dm.widthPixels - r.centerX())
            if (dx > dm.widthPixels * 0.25) continue
            val d = dx + r.centerY()
            if (d < bestD) {
                bestD = d
                best = n
            }
        }
        return best
    }

    private fun isLauncherPkg(p: String) =
        p.contains("launcher", true) || p == "com.miui.home" || p.endsWith(".home")

    private fun leaveForeign(root: AccessibilityNodeInfo, pkg: String) {
        if (pkg == "com.android.systemui") return
        val now = SystemClock.uptimeMillis()
        if (foreignSince == 0L) foreignSince = now
        // 8 секунд даём, чтобы закончился переход или реклама
        if (now - foreignSince < 8000) return
        if (now - foreignAt < 3500) return
        foreignAt = now
        foreignTries++
        val launcher = isLauncherPkg(pkg)
        // «Назад» только в чужом приложении и не больше двух раз; на рабочем столе он бесполезен
        if (!launcher && foreignTries <= 2) {
            note("вне игры ($pkg), жму «Назад»")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }
        if (foreignTries % 2 == 1) {
            note("открываю игру")
            openGame()
            return
        }
        val icon = collect(root).firstOrNull { it.text.equals("Playout", true) }
        if (icon != null) {
            note("жму значок Playout")
            tap(icon.cx, icon.cy)
        } else if (launcher) {
            note("открываю список приложений")
            val dm = resources.displayMetrics
            gestureSwipe(
                dm.widthPixels / 2,
                (dm.heightPixels * 0.85).toInt(),
                (dm.heightPixels * 0.3).toInt(),
                300,
                1
            )
        } else {
            note("не вижу значок Playout, жму «Назад»")
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun openGame() {
        val i = packageManager.getLaunchIntentForPackage("io.playout")
        if (i == null) {
            note("не вижу игру io.playout")
            return
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(i)
        } catch (e: Exception) {
            note("не смог открыть игру: ${e.javaClass.simpleName}")
        }
    }

    // ---------- diagnostics ----------

    fun diagnose() {
        val root = rootInActiveWindow
        val sb = StringBuilder()
        if (root == null) {
            sb.append("Служба не видит окно.")
        } else {
            val all = collect(root)
            sb.append("Пакет: ${root.packageName}\n")
            sb.append("Текстовых элементов: ${all.size}\n")
            sb.append("«Работает»: ${all.count { it.text.equals("Работает", true) }}, ")
            sb.append("«Спит»: ${all.count { it.text.equals("Спит", true) }}, ")
            sb.append("«Заменить»: ${all.count { isReplace(it.text) }}\n")
            sb.append("--- первые тексты:\n")
            all.take(30).forEach { sb.append(it.text).append("\n") }
        }
        diag = sb.toString()
        val short = if (root == null) "Окно не видно" else "Тексты на экране: ${collect(root).size}"
        Toast.makeText(this, short + ". Открой Monni Bot и нажми «Показать результат».", Toast.LENGTH_LONG).show()
    }
}
