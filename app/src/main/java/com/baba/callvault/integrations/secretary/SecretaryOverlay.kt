/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.secretary

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The secretary's panel ON TOP of the phone's call screen while it holds a carrier call: live captions
 * of both sides and three big buttons (take over, loudspeaker, hang up).
 *
 * "Display over other apps" (SYSTEM_ALERT_WINDOW, the window type TYPE_APPLICATION_OVERLAY) is what
 * caller-ID apps such as Truecaller draw with. A full-screen intent is not used: since Android 14 it is
 * granted by default only to calling and alarm apps (source.android.com/docs/core/permissions/fsi-limits).
 * The app op is allowed by the shell recorder host, so the user never has to find the setting.
 *
 * The captions need no audio at all: the customer's words come from speech-to-text as they speak, and
 * the secretary's from the hub before they are turned into voice, so the screen shows what it is
 * saying even if the voice did not reach the call.
 */
internal object SecretaryOverlay {
    private const val TAG = "CV:SecOverlay"
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var view: View? = null
    private var watch: Job? = null

    /** Asks the shell host for the overlay op when it is missing. Off the main thread: a binder call. */
    fun ensurePermission(context: Context): Boolean {
        if (Settings.canDrawOverlays(context)) return true
        val svc = RecorderConnection.service ?: return false
        return runCatching {
            svc.grantAppOp(context.packageName, "SYSTEM_ALERT_WINDOW", Process.myUid() / 100_000)   // Android user id = uid / PER_USER_RANGE (100000)
        }.onFailure { AppLogger.w(TAG, "overlay grant: ${it.message}") }.getOrDefault(false)
    }

    fun show(context: Context) = main.post {
        if (view != null) return@post
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) { AppLogger.w(TAG, "no overlay permission; notification controls only"); return@post }
        val dp = app.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val title = TextView(app).apply { textSize = 18f; setTextColor(Color.WHITE); text = "منشی هوشمند پشت خط است" }
        val mic = TextView(app).apply { textSize = 13f; setTextColor(0xFFB0BEC5.toInt()); text = "میکروفون گوشی بسته است" }
        val captions = TextView(app).apply { textSize = 17f; setTextColor(Color.WHITE); setLineSpacing(0f, 1.2f) }
        val scroll = ScrollView(app).apply { addView(captions) }
        fun button(label: String, color: Int, onClick: () -> Unit) = Button(app).apply {
            text = label; textSize = 16f; setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(color) }
            setOnClickListener { onClick() }
        }
        val takeover = button("من ادامه می‌دهم", 0xFF2E7D32.toInt()) { LiveSecretary.takeover() }
        val speaker = button("بلندگو", 0xFF455A64.toInt()) { LiveSecretary.setSpeaker(!LiveSecretary.ui.value.speaker) }
        val hang = button("قطع", 0xFFC62828.toInt()) { endCall(app); LiveSecretary.hangup() }
        val decline = button("الان نمی‌توانم", 0xFF6D4C41.toInt()) { LiveSecretary.decline() }.apply { visibility = View.GONE }
        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = { w: Float -> LinearLayout.LayoutParams(0, px(56), w).apply { marginStart = px(4); marginEnd = px(4) } }
            addView(decline, lp(1f)); addView(speaker, lp(1f)); addView(hang, lp(1f))
        }
        val root = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(px(16), px(16), px(16), px(16))
            background = GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(0xF0101820.toInt()) }
            addView(title); addView(mic)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(220)).apply { topMargin = px(10) })
            addView(takeover, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(64)).apply { topMargin = px(10) })
            addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8) })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM; x = 0; y = px(24); horizontalMargin = 0.03f }
        runCatching { app.getSystemService(WindowManager::class.java).addView(root, params) }
            .onFailure { AppLogger.w(TAG, "addView: ${it.message}"); return@post }
        view = root

        watch = scope.launch {
            LiveSecretary.ui.collect { ui ->
                val s = ui.state
                val text = buildString {
                    s.lines.takeLast(8).forEach { l ->
                        append(when (l.speaker) {
                            SecretaryEngine.Speaker.AGENT -> "🤖 منشی: "
                            SecretaryEngine.Speaker.CUSTOMER -> "👤 مشتری: "
                            SecretaryEngine.Speaker.EMPLOYEE -> "🧑‍💼 همکار: "
                        }).append(l.text).append('\n')
                    }
                    if (s.partial.isNotBlank()) append("👤 … ").append(s.partial)
                }
                captions.text = text.ifBlank { if (ui.starting) "در حال آماده شدن…" else "" }
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                speaker.text = if (ui.speaker) "پخش روی گوشی" else "پخش روی بلندگو"
                LiveSecretary.friendly(ui.error ?: s.error)?.let { mic.text = it }
                val calling = s.phase == SecretaryEngine.Phase.CALLING_STAFF
                val wanted = s.staffWanted && !calling && !s.phase.finished
                title.text = when {
                    calling -> "مشتری منتظر شماست! جواب دهید"
                    wanted -> "مشتری همکار خواست؛ منشی پیغام می‌گیرد"
                    else -> "منشی هوشمند پشت خط است"
                }
                takeover.text = if (calling || wanted) "جواب می‌دهم" else "من ادامه می‌دهم"
                decline.visibility = if (calling) View.VISIBLE else View.GONE
                (root.background as? GradientDrawable)?.setColor(when {
                    calling -> 0xF0B71C1C.toInt()                 // red: someone must come
                    wanted -> 0xF0E65100.toInt()                  // amber: quiet offer, the secretary carries on
                    else -> 0xF0101820.toInt()
                })
                if (calling) mic.text = "میکروفون تا زدن «جواب می‌دهم» بسته می‌ماند"
                if (s.phase.finished) {
                    takeover.isEnabled = false
                    mic.text = if (s.phase == SecretaryEngine.Phase.TRANSFERRED) "میکروفون باز شد؛ صحبت کنید" else "مکالمهٔ منشی تمام شد"
                }
            }
        }
    }

    fun hide() = main.post {
        watch?.cancel(); watch = null
        val v = view ?: return@post
        view = null
        runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) }
    }

    @SuppressLint("MissingPermission")   // ANSWER_PHONE_CALLS is required for the auto-answer that put us here
    @Suppress("DEPRECATION")
    fun endCall(app: Context) {
        runCatching { app.getSystemService(TelecomManager::class.java)?.endCall() }
            .onFailure { AppLogger.w(TAG, "endCall: ${it.message}") }
    }
}
