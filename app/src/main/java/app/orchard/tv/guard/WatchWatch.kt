package app.orchard.tv.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import app.orchard.tv.MainActivity
import app.orchard.tv.R
import app.orchard.tv.dream.AerialDream
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.Receivers

/**
 * Independent 10-second watch-time collector, reminder notifier, and daily-limit enforcer.
 * Mirrors KidsWatch's tick model without touching KidsWatch or Restricted state.
 */
object WatchWatch {
    private const val TICK_MS = 10_000L
    private const val BRING_BACK_DEBOUNCE_MS = 3_000L
    private const val ALARM_REQUEST_CODE = 7421

    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var lastTickAt = 0L
    private var broughtBackAt = Long.MIN_VALUE / 2

    /** Aerial's Home is resumed (MainActivity): time on Home is not counted. */
    var homeInFront = false
        set(value) {
            val prev = field
            if (app != null && !prev && value) {
                // Returning to Home: flush any uncounted watching interval without firing background popups.
                tick(returningHome = true)
            }
            field = value
            val ctx = app
            if (ctx != null) {
                if (!value) {
                    WatchTime.markLeftHome(System.currentTimeMillis())
                    lastTickAt = SystemClock.elapsedRealtime()
                    scheduleNextAlarm(ctx)
                } else {
                    WatchTime.clearLeftHome()
                    cancelAlarm(ctx)
                }
                handler.post { tick() }
            }
        }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            lastTickAt = SystemClock.elapsedRealtime()
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SHUTDOWN -> {
                    WatchTime.clearLeftHome()
                    cancelAlarm(context)
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (!homeInFront) {
                        WatchTime.markLeftHome(System.currentTimeMillis())
                        scheduleNextAlarm(context)
                    }
                }
            }
            poke()
        }
    }

    private fun screenFilter(): IntentFilter = IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_SHUTDOWN)
    }

    /** Called by [WatchAlarmReceiver] when a reminder or daily limit is due in the background. */
    fun onAlarm(context: Context) {
        if (app == null) {
            app = context.applicationContext
            AerialSettings.init(context)
            WatchTime.init(context)
            Receivers.register(app!!, screenReceiver, screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        tick(returningHome = false)
        val ctx = app ?: return
        if (!homeInFront) {
            scheduleNextAlarm(ctx)
        }
        handler.removeCallbacks(loop)
        handler.postDelayed(loop, TICK_MS)
    }

    private val loop = Runnable { tickAndPlan() }

    fun start(context: Context) {
        if (app == null) {
            app = context.applicationContext
            AerialSettings.init(context)
            WatchTime.init(context)
            Receivers.register(app!!, screenReceiver, screenFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        poke()
    }

    fun poke() {
        if (app == null) return
        handler.removeCallbacks(loop)
        handler.post(loop)
    }

    private fun tickAndPlan() {
        tick()
        handler.removeCallbacks(loop)
        handler.postDelayed(loop, TICK_MS)
    }

    private fun tick(returningHome: Boolean = false) {
        val ctx = app ?: return
        val now = System.currentTimeMillis()
        val at = SystemClock.elapsedRealtime()
        val since = if (lastTickAt == 0L) 0L else (at - lastTickAt).coerceAtLeast(0L)
        lastTickAt = at

        val interactive = ctx.getSystemService<PowerManager>()?.isInteractive != false
        val watching = interactive && !homeInFront && !AerialDream.showing
        val inWindow = WatchTime.isInActiveWindow(now)
        if (watching) {
            // Cap at MAX_RECOVER_MS so background Handler throttling on Android 6 does not drop watch time,
            // while overnight standby (also cleared by ACTION_SCREEN_OFF) is never counted.
            WatchTime.count(if (inWindow) since.coerceAtMost(WatchTime.MAX_RECOVER_MS) else 0L, now)
            if (!returningHome) WatchTime.markLeftHome(now)
        } else {
            WatchTime.count(0L, now)
        }

        if (returningHome) return

        // Daily limit enforcement takes priority: bring Aerial Home back without a redundant reminder Toast.
        if (WatchTime.locked && !WatchTime.unlockedToday && interactive && !homeInFront) {
            if (!WatchTime.reminded && WatchTime.todayMs >= WatchTime.reminderMinutes * 60_000L) {
                WatchTime.markReminded(now)
            }
            bringBack(ctx)
            return
        }

        // Daily reminder (only inside active window when limit is enabled; skipped if limit already triggered).
        if (watching && inWindow && !WatchTime.reminded && WatchTime.todayMs >= WatchTime.reminderMinutes * 60_000L) {
            WatchTime.markReminded(now)
            val mins = WatchTime.todayMinutes.coerceAtLeast(WatchTime.reminderMinutes)
            notifyUser(ctx, ctx.getString(R.string.watch_time_reminder_toast, mins))
        }
    }

    private fun scheduleNextAlarm(ctx: Context) {
        val am = ctx.getSystemService<AlarmManager>() ?: return
        val nextDelayMs = nextEventDelayMs() ?: run {
            cancelAlarm(ctx)
            return
        }
        val triggerAt = SystemClock.elapsedRealtime() + nextDelayMs.coerceAtLeast(1_000L)
        val pi = alarmPendingIntent(ctx)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
            DiagLog.i("watch_time: scheduled alarm in ${nextDelayMs / 1000}s")
        }.onFailure {
            DiagLog.i("watch_time: alarm schedule failed: $it")
        }
    }

    private fun cancelAlarm(ctx: Context) {
        val am = ctx.getSystemService<AlarmManager>() ?: return
        runCatching { am.cancel(alarmPendingIntent(ctx)) }
    }

    private fun alarmPendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, WatchAlarmReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(ctx, ALARM_REQUEST_CODE, intent, flags)
    }

    private fun nextEventDelayMs(): Long? {
        val now = System.currentTimeMillis()
        if (WatchTime.limitEnabled && !WatchTime.isInActiveWindow(now)) {
            return WatchTime.msUntilWindowStart(now)
        }
        val today = WatchTime.todayMs
        var soonest: Long? = null
        if (!WatchTime.reminded) {
            val rem = (WatchTime.reminderMinutes * 60_000L - today).coerceAtLeast(1_000L)
            soonest = rem
        }
        if (WatchTime.limitEnabled && !WatchTime.unlockedToday) {
            val lim = (WatchTime.activeLimitMinutes(now) * 60_000L - today).coerceAtLeast(1_000L)
            soonest = if (soonest == null) lim else minOf(soonest, lim)
        }
        return soonest
    }

    private fun notifyUser(ctx: Context, text: String) {
        DiagLog.i("watch_time: notice \"$text\"")
        showRedTopToast(ctx, text)
        // Repeat once after 3.2s so the banner stays visible for ~7s instead of ~3.5s.
        handler.postDelayed({ showRedTopToast(ctx, text) }, 3_200L)
    }

    @Suppress("DEPRECATION")
    private fun showRedTopToast(ctx: Context, text: String) {
        runCatching {
            val d = ctx.resources.displayMetrics.density
            val tv = TextView(ctx).apply {
                this.text = text
                setTextColor(0xFFFF453A.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.DEFAULT_BOLD
                setSingleLine(true)
                gravity = Gravity.CENTER
                val ph = (24 * d).toInt()
                val pv = (14 * d).toInt()
                setPadding(ph, pv, ph, pv)
                background = GradientDrawable().apply {
                    setColor(0xE61A0000.toInt())
                    cornerRadius = 16 * d
                    setStroke((2 * d).toInt().coerceAtLeast(1), 0xFFFF3B30.toInt())
                }
            }
            Toast(ctx).apply {
                duration = Toast.LENGTH_LONG
                setGravity(Gravity.CENTER, 0, 0)
                view = tv
                show()
            }
        }.onFailure {
            runCatching { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
        }
    }

    private fun bringBack(ctx: Context) {
        val now = SystemClock.uptimeMillis()
        if (now - broughtBackAt < BRING_BACK_DEBOUNCE_MS) return
        broughtBackAt = now
        DiagLog.i("watch_time: daily limit reached, bringing Aerial back")
        if (HomeGuardService.bringAerialBack()) return
        runCatching { ctx.startActivity(MainActivity.bringBackIntent(ctx)) }
            .onFailure { DiagLog.i("watch_time: could not bring Aerial back: $it") }
    }
}
