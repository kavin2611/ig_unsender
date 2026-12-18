package com.kavin.dmunsend

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ---- Safety limits. Keep them conservative; they exist so one run can't hammer your account. ----
private const val SESSION_CAP = 40                  // max confirmed unsends per run
private const val DAILY_CAP = 100                   // max confirmed unsends per calendar day
private const val PAUSE_BETWEEN_MS = 4000L          // fixed pause after every unsend
private const val MAX_PASSES = 2                    // second pass only retries rows that failed
private const val MAX_ATTEMPTS_PER_ROW = 2
private const val STOP_AFTER_FAILURES_IN_A_ROW = 3  // circuit breaker: Unsend may have stopped working
private const val UNCHANGED_LIMIT = 3               // identical screens in a row = end of list
private const val MENU_WAIT_MS = 4500L          // how long to wait for the Unsend item after a long-press

// ---- Instagram Android ids/labels, taken from the uiautomator dumps (they can change with app updates) ----
private const val IG = "com.instagram.android"
private const val LIST_HOST = "$IG:id/direct_thread_lazy_column_host"
private const val ACTIONS_OVERLAY = "$IG:id/message_actions_container"
private const val COMPOSER = "$IG:id/row_thread_composer_container"

class UnsendService : AccessibilityService() {

    private enum class Result { CONFIRMED, UNVERIFIED, FAILED, LEFT_CHAT, ABORTED }

    /** One message row. [b] is the bounding box of the row's content (not the full-width row). */
    private class Row(val label: String, val b: Rect, val outgoing: Boolean, val fp: String, val plain: Boolean)

    private class Screen(val rows: List<Row>, val list: Rect) {
        val sig: String = rows.joinToString("|") { it.label + "@" + it.b.top }
        fun count(label: String) = rows.count { it.outgoing && it.label == label }
    }

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var userStopped = false
    @Volatile private var lastReason = ""
    private var bar: LinearLayout? = null
    private var statusView: TextView? = null

    // ---------------------------------------------------------------- service + panel

    override fun onServiceConnected() {
        addPanel()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        running = false
    }

    override fun onDestroy() {
        running = false
        bar?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        bar = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addPanel() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xEE202020.toInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val tv = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            maxLines = 3
            text = "Open an Instagram chat, then press Start."
        }
        panel.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        fun button(label: String, action: () -> Unit) {
            val b = Button(this).apply {
                text = label
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { action() }
            }
            panel.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
        }
        button("Start") { startJob() }
        button("Stop") { stopJob() }
        button("Dump") { Thread { saveDump("manual dump"); say("Dump saved to failures.txt") }.start() }
        button("\u2715") { disableSelf() }   // turns the service off completely

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP }
        wm.addView(panel, lp)
        bar = panel
        statusView = tv
    }

    private fun say(s: String) {
        ui.post { statusView?.text = s }
    }

    private fun startJob() {
        if (running) return
        running = true
        userStopped = false
        say("Starting\u2026")
        Thread {
            try {
                runJob()
            } catch (e: Exception) {
                say("Error: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                running = false
            }
        }.start()
    }

    private fun stopJob() {
        if (!running) return
        userStopped = true
        running = false
        say("Stopping after the current step\u2026")
    }

    // ---------------------------------------------------------------- the job

    private fun runJob() {
        val prefs = getSharedPreferences("dm", MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        var doneToday = if (prefs.getString("day", "") == today) prefs.getInt("count", 0) else 0
        var confirmed = 0
        var failed = 0
        var unverified = 0
        var streak = 0
        val attempts = HashMap<String, Int>()
        val skip = HashSet<String>()
        val log = ArrayList<String>()
        var reason = "Reached the oldest message that would load."

        say("Going to the newest messages\u2026")
        goToNewest()

        passes@ for (pass in 1..MAX_PASSES) {
            if (!running) break
            skip.clear()
            var last = ""
            var same = 0
            while (running) {
                val screen = readScreen()
                if (screen == null) {
                    reason = "I can't see an open Instagram chat. Open the chat and press Start again."
                    break@passes
                }
                val candidates = screen.rows.filter {
                    it.outgoing && it.fp !in skip && (attempts[it.fp] ?: 0) < MAX_ATTEMPTS_PER_ROW
                }
                // Plain text first: photos/videos/reels may behave differently, and their
                // failures shouldn't block the texts or trip the safety stop.
                val target = candidates.lastOrNull { it.plain } ?: candidates.lastOrNull()
                if (target != null) {
                    if (confirmed >= SESSION_CAP) {
                        reason = "Session cap ($SESSION_CAP) reached. Take a break before another run."
                        break@passes
                    }
                    if (doneToday >= DAILY_CAP) {
                        reason = "Daily cap ($DAILY_CAP) reached. Try again tomorrow."
                        break@passes
                    }
                    say("Pass $pass \u00b7 unsent $confirmed \u00b7 working\u2026")
                    val kind = if (target.plain) "text" else "media"
                    val result = unsendRow(screen, target)
                    log.add("${short(target.label)} [$kind] -> $result" +
                        if (result != Result.CONFIRMED && lastReason.isNotEmpty()) " ($lastReason)" else "")
                    when (result) {
                        Result.CONFIRMED -> {
                            confirmed++; doneToday++; streak = 0
                            prefs.edit().putString("day", today).putInt("count", doneToday).apply()
                        }
                        Result.UNVERIFIED, Result.FAILED -> {
                            if (result == Result.UNVERIFIED) unverified++ else failed++
                            if (target.plain) streak++
                            attempts[target.fp] = (attempts[target.fp] ?: 0) + 1
                            skip.add(target.fp)
                        }
                        Result.LEFT_CHAT -> {
                            reason = "Instagram left the chat screen, so I stopped."
                            break@passes
                        }
                        Result.ABORTED -> break@passes
                    }
                    if (streak >= STOP_AFTER_FAILURES_IN_A_ROW) {
                        reason = "Stopped: $streak text messages in a row didn't unsend. Check by hand that Unsend still works before trying again."
                        break@passes
                    }
                    sleepMs(PAUSE_BETWEEN_MS)
                    continue
                }
                // Nothing left to do on this screen: move toward older messages.
                if (screen.sig == last) same++ else same = 0
                last = screen.sig
                if (same >= UNCHANGED_LIMIT) break
                say("Pass $pass \u00b7 unsent $confirmed \u00b7 scrolling up\u2026")
                drag(screen.list, towardOlder = true)
                sleepMs(1500)
            }
            if (!running) break
            if (pass < MAX_PASSES && failed + unverified > 0) {
                say("Second look at the rows that failed\u2026")
                goToNewest()
            } else {
                break
            }
        }

        if (userStopped) reason = "Stopped by you."
        val remaining = readScreen()?.rows?.count { it.outgoing }
        val stamp = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        val report = buildString {
            append("Run finished at $stamp\n$reason\n\n")
            append("Confirmed unsent: $confirmed\n")
            append("Failed (menu or tap didn't work): $failed\n")
            append("Unverified (tapped, but couldn't confirm it vanished): $unverified\n")
            append("Your messages still fully visible on the last screen: ${remaining ?: "unknown"}\n\n")
            append("Older history that never loaded can't be checked by this tool.\n\n")
            append("Attempts (oldest first):\n")
            append(log.takeLast(40).joinToString("\n"))
        }
        prefs.edit().putString("last_report", report).apply()
        say("Done \u00b7 $confirmed unsent \u00b7 $failed failed \u00b7 $unverified unverified. $reason")
    }

    private fun short(s: String) = if (s.length > 28) s.take(28) + "\u2026" else s

    private fun unsendRow(screen: Screen, row: Row): Result {
        lastReason = ""
        val kind = if (row.plain) "text" else "media"
        val before = screen.count(row.label)
        if (!press(row.b.centerX(), row.b.centerY(), 700)) {
            lastReason = "long-press was not accepted"
            return Result.FAILED
        }

        var item: AccessibilityNodeInfo? = null
        val deadline = System.currentTimeMillis() + MENU_WAIT_MS
        while (item == null && running && System.currentTimeMillis() < deadline) {
            sleepMs(250)
            item = findUnsend()
        }
        if (!running) {
            dismissOverlay()
            return Result.ABORTED
        }
        if (item == null) {
            lastReason = "no Unsend item appeared after the long-press"
            saveDump("$kind row '${short(row.label)}': $lastReason")   // captured while the menu state is still on screen
            dismissOverlay()
            return if (readScreen() == null) Result.LEFT_CHAT else Result.FAILED
        }
        if (!tap(item)) {
            lastReason = "tapping Unsend didn't register"
            saveDump("$kind row '${short(row.label)}': $lastReason")
            dismissOverlay()
            return Result.FAILED
        }
        sleepMs(1500)
        val after = readScreen()
        if (after == null) {
            lastReason = "couldn't re-read the chat after tapping Unsend"
            return Result.UNVERIFIED
        }
        // Verified = one fewer outgoing row with this same label is on screen.
        if (after.count(row.label) < before) return Result.CONFIRMED
        lastReason = "row still on screen after tapping Unsend"
        saveDump("$kind row '${short(row.label)}': $lastReason")
        return Result.UNVERIFIED
    }

    /** Writes every Instagram window's accessibility tree to failures.txt in the app's files folder. */
    private fun saveDump(why: String) {
        try {
            val sb = StringBuilder()
            sb.append("=== ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                .append("  ").append(why).append('\n')
            allRoots().forEachIndexed { i, r ->
                sb.append("--- window ").append(i).append('\n')
                dumpNode(r, 0, sb)
            }
            val f = java.io.File(getExternalFilesDir(null), "failures.txt")
            if (f.exists() && f.length() > 400_000) f.delete()
            f.appendText(sb.toString())
        } catch (e: Exception) {
        }
    }

    private fun dumpNode(n: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        if (depth > 40) return
        val b = Rect()
        n.getBoundsInScreen(b)
        sb.append("  ".repeat(depth))
            .append(n.className?.toString()?.substringAfterLast('.'))
            .append(" id=").append(n.viewIdResourceName?.substringAfter(":id/").orEmpty())
            .append(" t=").append(n.text?.toString().orEmpty())
            .append(" d=").append(n.contentDescription?.toString().orEmpty())
            .append(" c=").append(if (n.isClickable) 1 else 0)
            .append(" l=").append(if (n.isLongClickable) 1 else 0)
            .append(' ').append(b.toShortString()).append('\n')
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            dumpNode(c, depth + 1, sb)
        }
    }

    // ---------------------------------------------------------------- reading the screen

    private fun allRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) w.root?.let { out.add(it) }
        } catch (e: Exception) {
        }
        rootInActiveWindow?.let { out.add(it) }
        return out
    }

    private fun scrollable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isScrollable) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            scrollable(c)?.let { return it }
        }
        return null
    }

    /** Union of all descendant bounds + their text/description, so photos, cards etc. work like text. */
    private fun collect(n: AccessibilityNodeInfo, out: Rect, labels: MutableList<String>, sized: IntArray) {
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val b = Rect()
            c.getBoundsInScreen(b)
            if (b.width() > 0 && b.height() > 0) {
                sized[0]++
                if (out.isEmpty) out.set(b) else out.union(b)
            }
            c.text?.let { if (it.isNotBlank()) labels.add(it.toString()) }
            c.contentDescription?.let { if (it.isNotBlank()) labels.add(it.toString()) }
            collect(c, out, labels, sized)
        }
    }

    private fun readScreen(): Screen? {
        for (root in allRoots()) {
            val host = root.findAccessibilityNodeInfosByViewId(LIST_HOST).firstOrNull() ?: continue
            val list = scrollable(host) ?: continue
            val lb = Rect()
            list.getBoundsInScreen(lb)
            val minTop = maxOf(lb.top, bar?.height ?: 0) + 4
            // The list extends under the message box; rows behind it can't be long-pressed.
            val composerTop = root.findAccessibilityNodeInfosByViewId(COMPOSER).firstOrNull()?.let {
                val r = Rect()
                it.getBoundsInScreen(r)
                r.top
            } ?: lb.bottom
            val maxBottom = minOf(lb.bottom, composerTop) - 4
            val rows = ArrayList<Row>()
            var above = ""
            for (i in 0 until list.childCount) {
                val node = list.getChild(i) ?: continue
                val rb = Rect()
                node.getBoundsInScreen(rb)
                val content = Rect()
                val labels = ArrayList<String>()
                val sized = IntArray(1)
                collect(node, content, labels, sized)
                if (content.isEmpty) continue
                val label = labels.joinToString(" ").trim().ifEmpty { "(media)" }
                // Outgoing = content hugging the right edge, nothing in the avatar gutter on the left,
                // tall enough to be a message (timestamps and "Seen" lines are short or start far left),
                // and fully visible (clipped rows are never touched).
                val whole = rb.top >= minTop && rb.bottom <= maxBottom
                val outgoing = whole &&
                    content.left >= lb.left + lb.width() * 18 / 100 &&
                    content.right >= lb.right - 60 &&
                    content.height() >= 60
                // "Plain" = a single text node and nothing else, i.e. an ordinary text message.
                rows.add(Row(label, content, outgoing, "$label|$above", sized[0] == 1 && labels.size == 1))
                above = label
            }
            return Screen(rows, lb)
        }
        return null
    }

    private fun firstMatch(n: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n.viewIdResourceName == LIST_HOST) return null   // never match text inside the message list
        if (test(n)) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            firstMatch(c, test)?.let { return it }
        }
        return null
    }

    private fun findUnsend(): AccessibilityNodeInfo? {
        for (root in allRoots()) {
            val hit = firstMatch(root) { n ->
                listOf(n.text, n.contentDescription).any { v ->
                    val t = v?.toString()?.trim()?.lowercase(Locale.ROOT) ?: return@any false
                    t == "unsend" || t.startsWith("unsend ")
                }
            }
            if (hit != null) return hit
        }
        return null
    }

    /** Back closes the long-press overlay, but would leave the chat if no overlay is open, so check first. */
    private fun dismissOverlay() {
        val open = allRoots().any { it.findAccessibilityNodeInfosByViewId(ACTIONS_OVERLAY).isNotEmpty() }
        if (open) performGlobalAction(GLOBAL_ACTION_BACK)
        sleepMs(700)
    }

    // ---------------------------------------------------------------- touch input

    private fun tap(n: AccessibilityNodeInfo): Boolean {
        var c: AccessibilityNodeInfo? = n
        var depth = 0
        while (c != null && depth < 5) {
            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            c = c.parent
            depth++
        }
        val b = Rect()
        n.getBoundsInScreen(b)
        return press(b.centerX(), b.centerY(), 60)
    }

    private fun point(x: Int, y: Int) = Path().apply { moveTo(x.toFloat(), y.toFloat()) }

    private fun press(x: Int, y: Int, ms: Long): Boolean =
        gesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(point(x, y), 0, ms)).build())

    /**
     * Slow drag that ends with a short hold, so the list doesn't fling past messages.
     * towardOlder = finger moves down, revealing older messages above.
     */
    private fun drag(list: Rect, towardOlder: Boolean) {
        val x = list.centerX()
        val h = list.height()
        val y1 = list.top + h * (if (towardOlder) 25 else 75) / 100
        val y2 = list.top + h * (if (towardOlder) 75 else 25) / 100
        val move = Path().apply {
            moveTo(x.toFloat(), y1.toFloat())
            lineTo(x.toFloat(), y2.toFloat())
        }
        val first = GestureDescription.StrokeDescription(move, 0, 700, true)
        gesture(GestureDescription.Builder().addStroke(first).build())
        val hold = first.continueStroke(point(x, y2), 0, 150, false)
        gesture(GestureDescription.Builder().addStroke(hold).build())
    }

    /** Scrolls until the screen stops changing, i.e. the newest messages are showing. */
    private fun goToNewest() {
        var last = ""
        var same = 0
        while (running && same < UNCHANGED_LIMIT) {
            val s = readScreen() ?: return
            if (s.sig == last) same++ else same = 0
            last = s.sig
            drag(s.list, towardOlder = false)
            sleepMs(900)
        }
    }

    private fun gesture(g: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val accepted = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, ui)
        if (!accepted) return false
        latch.await(6, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            running = false
        }
    }
}