package io.github.mathumaker.yaps.ui.editor.crop

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Tiered crisp haptic feedback helper for Magnetic Edge Snapping:
 * - API 34+ (Android 14+): View.performHapticFeedback(SEGMENT_TICK)
 * - API 31–33 (Android 12–13): VibratorManager + Composition.PRIMITIVE_TICK
 * - API 29–30 (Android 10–11): VibrationEffect.EFFECT_TICK
 * - API 26–28: HapticFeedbackConstants.CLOCK_TICK
 */
object SnapHapticsHelper {

    fun triggerSnapTick(
        view: View,
        context: Context,
        enabled: Boolean,
    ) {
        if (!enabled) return

        // API 34+: Crisp hardware-tuned segment tick
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val handled = runCatching {
                view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_TICK)
            }.getOrDefault(false)
            if (handled) return
        }

        // API 31+: Composition PRIMITIVE_TICK via VibratorManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibrated = runCatching {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                val vibrator = manager?.defaultVibrator ?: return@runCatching false
                if (!vibrator.hasVibrator()) return@runCatching false
                if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)) {
                    val effect = VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.72f)
                        .compose()
                    vibrator.vibrate(effect)
                } else {
                    vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                }
                true
            }.getOrDefault(false)
            if (vibrated) return
        }

        // API 29–30: Predefined EFFECT_TICK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val vibrated = runCatching {
                val vibrator = context.getSystemService(Vibrator::class.java) ?: return@runCatching false
                if (!vibrator.hasVibrator()) return@runCatching false
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                true
            }.getOrDefault(false)
            if (vibrated) return
        }

        // API 26–28 or fallback when hardware vibrator is absent
        runCatching {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    fun triggerCornerGrabTick(
        view: View,
        enabled: Boolean,
    ) {
        if (!enabled) return
        runCatching {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }
}
