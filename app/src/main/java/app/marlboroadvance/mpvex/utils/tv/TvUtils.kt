package app.marlboroadvance.mpvex.utils.tv

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Returns true if the device is an Android TV or Google TV.
 *
 * We check [UiModeManager.getCurrentModeType] against [Configuration.UI_MODE_TYPE_TELEVISION].
 * This is the most reliable way to detect a TV, as it is set by the system on all certified
 * Android TV devices and covers Google TV as well.
 */
fun Context.isAndroidTV(): Boolean {
    val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager ?: return false
    return uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

/**
 * Composable helper that returns whether the current device is an Android TV.
 * The result is stable across recompositions (remembered for the lifetime of the composition).
 */
@Composable
fun rememberIsAndroidTV(): Boolean {
    val context = LocalContext.current
    return remember(context) { context.isAndroidTV() }
}
