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
        private var lastTapAt = 0L
    private var offSince = 0L
    private var recoverTries = 0
    private var recoverAt = 0L
    private var pausedUntil = 0L
    private var foreignTries = 0
    private var foreignAt = 0L
    private var popupAt = 0L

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
        scrollForward = true
        endHits = 0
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

    // null = прокручиваемый список не найден, true/false = результат прокрутки (false = конец списка)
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

    // Ограничивает поиск областью окна «Кто заменит ...», чтобы не цеплять карточки на заднем плане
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
            !isLv(it.text) && !isBadge(it.text) && !it.text.contains("Lv ") &&
                abs(it.r.left - lv.r.left) < 60 &&
                (lv.cy - it.cy) in 15..140
        }.maxByOrNull { it.cy }

    private fun nameOfRow(all: List<T>, rep: T): T? =
        all.filter {
            abs(it.cy - rep.cy) < 45 && it.cx < rep.cx &&
                !isBadge(it.text) && !isReplace(it.text)
        }.minByOrNull { it.r.left }
            // ---------- main loop ----------

    private fun step() {
        val root = rootInActiveWindow ?: return
                    private fun step() {
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg != "io.playout") {
            leaveForeign(pkg)
            return
        }
        foreignTries = 0
        val now = SystemClock.uptimeMillis()
        val all = collect(root)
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
            State.COOLDOWN -> if (now - since > 1200) setState(State.IDLE)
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
            } else if (reps.isNotEmpty()) {
                note("не вижу $owedSub, отменяю возврат")
                owedSleeper = ""
                owedSub = ""
            } else {
                return
            }
        }

        val top = topNames()
        for (s in all.filter { it.text.equals("Спит", true) }) {
            val rep = reps.filter { it.cy < s.cy && (s.cy - it.cy) < 250 }.maxByOrNull { it.cy } ?: continue
            val nm = nameOfRow(all, rep) ?: continue
            if (top.none { it.equals(nm.text, true) }) continue
            sleeper = nm.text
            note("уснул $sleeper, меняю")
            tap(rep.cx, rep.cy)
            setState(State.WAIT_DIALOG_1)
            return
        }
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

    private fun pickSleeperX(all: List<T>, title: T?) {
        if (title == null) return
        if (!title.text.contains(substitute, true)) {
            note("не то окно, закрываю")
            performGlobalAction(GLOBAL_ACTION_BACK)
            setState(State.IDLE)
            return
        }
        val scope = dialogScope(title, all)
        val hit = scope.firstOrNull { it.cy > title.cy && it.text.equals(sleeper, true) }
            ?: scope.firstOrNull { it.cy > title.cy && it.text.startsWith("$sleeper,", true) }
        if (hit != null) {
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
        scrollTries++
        if (scrollTries == 1) {
            val seen = scope.filter { isLv(it.text) }.mapNotNull { nameAbove(scope, it)?.text }
                .take(8).joinToString(", ")
            note("в списке: $seen")
        }
        if (scrollTries > 70) {
            note("не нашёл $sleeper в списке")
            setState(State.IDLE)
            return
        }
        val r = scrollList(scope, scrollForward)
        if (r == null) {
            swipeList(scrollForward)
        } else if (!r) {
            endHits++
            if (endHits >= 3) {
                note("не нашёл $sleeper в списке")
                setState(State.IDLE)
                return
            }
            scrollForward = !scrollForward
        }
    }
         private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun swipeSlow(x: Int, y1: Int, y2: Int) {
        val p = Path().apply {
            moveTo(x.toFloat(), y1.toFloat())
            lineTo(x.toFloat(), y2.toFloat())
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 600))
            .build()
        dispatchGesture(g, null, null)
    }

    private val seenNames = LinkedHashSet<String>()
    private var lastSwipeAt = 0L
    private var lastSig = ""
    private var stagnant = 0
    private var turned = false
    private var dirFwd = true

    private fun failReturn() {
        val first = sleeper.substringBefore(' ')
        note(
            "не нашёл $sleeper; видел ${seenNames.size} монни; похожие: " +
                seenNames.filter { it.contains(first, true) }.take(5)
        )
        setState(State.IDLE)
    }

    private fun pickSleeperY(all: List<T>, title: T?) {
        if (title == null) return
        if (!title.text.contains(substitute, true)) {
            note("не то окно, закрываю")
            performGlobalAction(GLOBAL_ACTION_BACK)
            setState(State.IDLE)
            return
        }
        val scope = dialogScope(title, all)
        if (scrollTries == 0) {
            seenNames.clear()
            lastSwipeAt = 0L
            lastSig = ""
            stagnant = 0
            turned = false
            dirFwd = true
        }
        val rows = scope.filter { isLv(it.text) && it.cy > title.cy }.sortedBy { it.cy }
        val names = rows.mapNotNull { nameAbove(scope, it)?.text }
        seenNames.addAll(names)
        val want = norm(sleeper)
        val hit = scope.firstOrNull {
            it.cy > title.cy &&
                (norm(it.text) == want || (it.text.contains(",") && norm(it.text).startsWith(want)))
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastSwipeAt < 900) return
        if (hit != null) {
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
        if (scrollTries == 0) {
            note("в списке: " + names.take(6).joinToString(", "))
        }
        val sig = names.joinToString("|")
        if (scrollTries > 0) {
            if (sig == lastSig) stagnant++ else stagnant = 0
        }
        lastSig = sig
        if (stagnant >= 2) {
            if (!turned) {
                turned = true
                dirFwd = false
                stagnant = 0
            } else {
                failReturn()
                return
            }
        }
        if (scrollTries > 60) {
            failReturn()
            return
        }
        val yTop = rows.firstOrNull()?.cy ?: (title.cy + 400)
        val yBot = rows.lastOrNull()?.cy ?: (title.cy + 1000)
        val dist = ((yBot - yTop) * 0.8).toInt().coerceAtLeast(200)
        val mid = (yTop + yBot) / 2
        val x = resources.displayMetrics.widthPixels / 2
        if (dirFwd) swipeSlow(x, mid + dist / 2, mid - dist / 2)
        else swipeSlow(x, mid - dist / 2, mid + dist / 2)
        lastSwipeAt = now
        scrollTries++
    }
        private var method = 0
    private var everMoved = false
    private var methodLogged = false

    private val gcb = object : AccessibilityService.GestureResultCallback() {
        override fun onCancelled(gestureDescription: GestureDescription?) {
            note("жест отменён системой")
        }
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

    private fun findScrollers(n: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (n == null) return
        val can = n.isScrollable || n.actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        if (can) out.add(n)
        for (i in 0 until n.childCount) findScrollers(n.getChild(i), out)
    }

    private fun doScroll(m: Int, rows: List<T>, title: T): Boolean {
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
            if (best == null) {
                if (!methodLogged) {
                    note("системной прокрутки нет")
                    methodLogged = true
                }
                return false
            }
            val ok = best.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            if (!methodLogged) {
                note("системная прокрутка: $ok")
                methodLogged = true
            }
            return ok
        }
        return when (m) {
            1 -> gestureSwipe(x, yBot, yTop, 600, 1)
            2 -> gestureSwipe(x, yBot, yTop, 200, 1)
            else -> gestureSwipe((dm.widthPixels * 0.8).toInt(), yBot + 40, yTop - 40, 900, 8)
        }
    }

    private fun pickSleeperZq(all: List<T>, title: T?) {
        if (title == null) return
        if (!title.text.contains(substitute, true)) {
            note("не то окно, закрываю")
            performGlobalAction(GLOBAL_ACTION_BACK)
            setState(State.IDLE)
            return
        }
        val scope = dialogScope(title, all)
        if (scrollTries == 0) {
            seenNames.clear()
            lastSwipeAt = 0L
            lastSig = ""
            stagnant = 0
            method = 0
            everMoved = false
            methodLogged = false
        }
        val rows = scope.filter { isLv(it.text) && it.cy > title.cy }.sortedBy { it.cy }
        val names = rows.mapNotNull { nameAbove(scope, it)?.text }
        seenNames.addAll(names)
        val want = norm(sleeper)
        val hit = scope.firstOrNull {
            it.cy > title.cy &&
                (norm(it.text) == want || (it.text.contains(",") && norm(it.text).startsWith(want)))
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastSwipeAt < 800) return
        if (hit != null) {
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
        if (scrollTries == 0) {
            note("в списке: " + names.take(6).joinToString(", "))
        }
        val sig = names.joinToString("|")
        if (scrollTries > 0) {
            if (sig == lastSig) {
                stagnant++
            } else {
                stagnant = 0
                everMoved = true
            }
        }
        lastSig = sig
        if (stagnant >= 2) {
            if (everMoved) {
                failReturn()
                return
            }
            note("способ $method не двигает список")
            method++
            stagnant = 0
            methodLogged = false
            if (method > 3) {
                failReturn()
                return
            }
        }
        if (scrollTries > 90) {
            failReturn()
            return
        }
        doScroll(method, rows, title)
        lastSwipeAt = now
        scrollTries++
    }
        private var scrAt = 0L
    private var scrSig = ""
    private var scrNoChange = 0
    private var scrForward = true
    private var scrTurned = false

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
            if (best == null) return false
            val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            return best.performAction(act)
        }
        val from = if (forward) yBot else yTop
        val to = if (forward) yTop else yBot
        return when (m) {
            1 -> gestureSwipe(x, from, to, 500, 1)
            2 -> gestureSwipe(x, from, to, 250, 1)
            else -> gestureSwipe((dm.widthPixels * 0.8).toInt(), from, to, 800, 8)
        }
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
            if (scrAt != 0L && now - scrAt < 700) return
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
            if (now - scrAt < 500) return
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
                failReturn()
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
        failReturn()
    }
       private val closeWords = listOf("закрыть", "close", "пропустить", "skip", "skip ad", "x", "✕", "×")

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
        if (recoverTries > 12) {
            note("не могу вернуться на «Пассив», пауза 60 сек")
            pausedUntil = now + 60000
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
        val minY = resources.displayMetrics.heightPixels * 0.8
        val tab = all.firstOrNull { it.text.equals("Пассив", true) && it.cy > minY }
        if (recoverTries % 2 == 1 && tab != null) {
            note("не тот экран, жму вкладку «Пассив»")
            tap(tab.cx, tab.cy)
        } else {
            note("не тот экран, жму «Назад»")
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun leaveForeign(pkg: String) {
        if (pkg == "com.android.systemui") return
        val now = SystemClock.uptimeMillis()
        if (now - lastTapAt > 30000) {
            foreignTries = 0
            return
        }
        if (foreignTries >= 3 || now - foreignAt < 2500) return
        foreignAt = now
        foreignTries++
        if (foreignTries == 1) {
            note("вышел из игры ($pkg), жму «Назад»")
            performGlobalAction(GLOBAL_ACTION_BACK)
        } else {
            note("открываю игру")
            openGame()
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
    
