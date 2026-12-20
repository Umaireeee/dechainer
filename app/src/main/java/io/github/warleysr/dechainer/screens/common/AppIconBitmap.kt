package io.github.warleysr.dechainer.screens.common

import android.graphics.drawable.Drawable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decodes a drawable into an [ImageBitmap] off the main thread. */
@Composable
fun rememberDrawableBitmap(drawable: Drawable?, key: Any? = null): ImageBitmap? {
    val state = produceState<ImageBitmap?>(null, key, drawable) {
        value = if (drawable == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { drawable.toBitmap().asImageBitmap() }.getOrNull()
            }
        }
    }
    return state.value
}

/** Loads and decodes an installed app icon off the main thread. */
@Composable
fun rememberPackageIconBitmap(packageName: String): ImageBitmap? {
    val context = LocalContext.current
    val state = produceState<ImageBitmap?>(null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(packageName)
                    .toBitmap()
                    .asImageBitmap()
            }.getOrNull()
        }
    }
    return state.value
}
