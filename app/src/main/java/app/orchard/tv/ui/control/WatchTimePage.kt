package app.orchard.tv.ui.control

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.orchard.tv.CcPage
import app.orchard.tv.HomeViewModel
import app.orchard.tv.Overlay
import app.orchard.tv.R
import app.orchard.tv.guard.WatchTime
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.smoothBackground
import app.orchard.tv.ui.home.MenuRow
import app.orchard.tv.ui.home.PinMode
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import java.time.format.DateTimeFormatter

private val DAY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")

/**
 * Control Center page for daily watch time: today's total, reminder threshold, daily limit,
 * PIN unlock when locked, and 7-day history.
 */
@Composable
internal fun WatchTimePage(vm: HomeViewModel, takeFocus: Boolean) {
    val first = remember { FocusRequester() }
    LaunchedEffect(takeFocus) {
        if (!takeFocus) return@LaunchedEffect
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }

    val history = remember(WatchTime.historyVersion) { WatchTime.history(7) }
    val maxMs = remember(history) { history.maxOfOrNull { it.ms }?.coerceAtLeast(60_000L) ?: 60_000L }

    Column {
        BasicText(stringResource(R.string.watch_time_title), style = Type.Headline)
        Spacer(Modifier.height(4.dp))
        BasicText(
            stringResource(R.string.watch_time_today, WatchTime.todayMinutes),
            style = Type.Callout.copy(color = Palette.SecondaryLabel),
        )

        if (WatchTime.locked && !WatchTime.unlockedToday) {
            Spacer(Modifier.height(8.dp))
            BasicText(
                stringResource(R.string.watch_time_limit_reached),
                style = Type.Caption.copy(color = Palette.Red),
            )
            Spacer(Modifier.height(6.dp))
            MenuRow(
                Glyph.Shield,
                stringResource(R.string.watch_time_unlock_pin),
                focusRequester = first,
                onClick = {
                    if (AerialSettings.pinSet) {
                        vm.overlay = Overlay.Pin(PinMode.Verify) {
                            WatchTime.unlock()
                            vm.overlay = Overlay.ControlCenter(CcPage.WatchTime)
                        }
                    } else {
                        WatchTime.unlock()
                    }
                },
            )
        } else if (WatchTime.limitEnabled && WatchTime.unlockedToday) {
            Spacer(Modifier.height(6.dp))
            BasicText(
                stringResource(R.string.watch_time_unlocked_hint),
                style = Type.Caption.copy(color = Palette.Blue),
            )
        }

        Spacer(Modifier.height(10.dp))
        StepperRow(
            label = stringResource(R.string.watch_time_reminder),
            value = stringResource(R.string.watch_time_minutes, WatchTime.reminderMinutes),
            focusRequester = if (WatchTime.locked && !WatchTime.unlockedToday) null else first,
            onStep = { delta ->
                val next = stepMinutes(WatchTime.reminderMinutes, delta, allowZero = false)
                WatchTime.setReminder(next)
            },
        )
        Spacer(Modifier.height(4.dp))
        MenuRow(
            Glyph.Switches,
            stringResource(R.string.watch_time_limit_toggle),
            trailing = stringResource(if (WatchTime.limitEnabled) R.string.watch_time_on else R.string.watch_time_off),
            dot = if (WatchTime.limitEnabled) Palette.Blue else null,
            onClick = {
                if (!WatchTime.limitEnabled) {
                    if (!AerialSettings.pinSet) {
                        vm.overlay = Overlay.Pin(PinMode.Create) {
                            WatchTime.enableLimit(true)
                            vm.overlay = Overlay.ControlCenter(CcPage.WatchTime)
                        }
                    } else {
                        WatchTime.enableLimit(true)
                    }
                } else {
                    WatchTime.enableLimit(false)
                }
            },
        )
        if (WatchTime.limitEnabled) {
            Spacer(Modifier.height(4.dp))
            StepperRow(
                label = stringResource(R.string.watch_time_limit_weekday),
                value = stringResource(R.string.watch_time_minutes, WatchTime.limitMinutes),
                onStep = { delta ->
                    val next = stepMinutes(WatchTime.limitMinutes, delta, allowZero = false)
                    WatchTime.setLimit(next)
                },
            )
            Spacer(Modifier.height(4.dp))
            StepperRow(
                label = stringResource(R.string.watch_time_limit_weekend),
                value = stringResource(R.string.watch_time_minutes, WatchTime.weekendLimitMinutes),
                onStep = { delta ->
                    val next = stepMinutes(WatchTime.weekendLimitMinutes, delta, allowZero = false)
                    WatchTime.setWeekendLimit(next)
                },
            )
        }

        Spacer(Modifier.height(12.dp))
        BasicText(
            stringResource(R.string.watch_time_recent_7d),
            style = Type.Caption.copy(color = Palette.SecondaryLabel),
        )
        Spacer(Modifier.height(6.dp))
        history.forEachIndexed { index, item ->
            val dayLabel = when (index) {
                0 -> stringResource(R.string.watch_time_day_today)
                1 -> stringResource(R.string.watch_time_day_yesterday)
                else -> item.date.format(DAY_FMT)
            }
            val fraction = (item.ms.toFloat() / maxMs.toFloat()).coerceIn(0f, 1f)
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    dayLabel,
                    style = Type.Caption.copy(color = Palette.SecondaryLabel),
                    modifier = Modifier.width(46.dp),
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Palette.Glass),
                ) {
                    if (fraction > 0f) {
                        Box(
                            Modifier
                                .fillMaxWidth(fraction.coerceAtLeast(0.04f))
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (index == 0) Palette.Blue else Palette.SecondaryLabel),
                        )
                    }
                }
                BasicText(
                    stringResource(R.string.watch_time_minutes_short, item.minutes),
                    style = Type.Caption,
                    modifier = Modifier.width(44.dp),
                )
            }
        }
    }
}

/**
 * A focusable row adjusted with D-pad Left/Right (or OK/Click to increment).
 */
@Composable
private fun StepperRow(
    label: String,
    value: String,
    focusRequester: FocusRequester? = null,
    onStep: (Int) -> Unit,
) {
    Pressable(
        onClick = { onStep(1) },
        focusRequester = focusRequester,
        focusedScale = 1.03f,
        modifier = Modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.nativeKeyEvent.keyCode) {
                    NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                        onStep(-1); true
                    }
                    NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                        onStep(1); true
                    }
                    else -> false
                }
            },
    ) { state ->
        val bg by animateColorAsState(
            if (state.focused) Palette.Focus else Palette.Glass,
            tween(140, easing = Motion.EaseOut),
            label = "watch-stepper-bg",
        )
        val fg = if (state.focused) Palette.OnFocus else Palette.Label
        val sub = if (state.focused) Palette.OnFocus.copy(alpha = 0.72f) else Palette.SecondaryLabel
        Row(
            Modifier
                .fillMaxWidth()
                .smoothBackground({ bg }, 12.dp)
                .height(42.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(label, style = Type.Body.copy(color = fg))
            BasicText("‹ $value ›", style = Type.Callout.copy(color = sub))
        }
    }
}

/**
 * Steps minutes smoothly on a TV remote: 1-minute steps up to 10 min (easy testing),
 * 5-minute steps above 10 min.
 */
private fun stepMinutes(current: Int, delta: Int, allowZero: Boolean): Int {
    val min = if (allowZero) 0 else 1
    val max = 720
    if (delta > 0) {
        return when {
            current < 10 -> (current + 1).coerceAtMost(max)
            else -> (((current / 5) + 1) * 5).coerceAtMost(max)
        }
    } else {
        return when {
            current <= min -> min
            current <= 10 -> (current - 1).coerceAtLeast(min)
            else -> (((current - 1) / 5) * 5).coerceAtLeast(10)
        }
    }
}
