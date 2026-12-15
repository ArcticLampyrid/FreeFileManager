package dev.cubewhy.freefilemanager.util

import android.os.Build
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

fun HapticFeedback.performTickHapticFeedback(frequent: Boolean = false) {
    val feedbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        if (frequent) {
            HapticFeedbackType.SegmentFrequentTick
        } else {
            HapticFeedbackType.SegmentTick
        }
    } else {
        HapticFeedbackType.TextHandleMove
    }
    performHapticFeedback(feedbackType)
}