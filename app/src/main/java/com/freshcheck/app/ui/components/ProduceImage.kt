package com.freshcheck.app.ui.components
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Local images only. Decode off main thread and downsample; failures keep the labelled illustration.
 * Member 2/3 owns URI grants and retention. Remote URLs are intentionally not fetched.
 */
@Composable
fun ProduceImage(uri: String?, description: String, modifier: Modifier = Modifier) {
    val resolver = LocalContext.current.contentResolver
    // New URI/resolver starts with an empty state; a late old decode cannot replace its image.
    val bitmap by key(uri, resolver) {
        produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                decodeProduceBitmap(uri, { resolver.openInputStream(it) }, job::ensureActive)
            }
        }
    }
    Box(modifier.clearAndSetSemantics { contentDescription = if (bitmap == null) "$description · illustration placeholder" else description }) {
        if (bitmap != null) Image(bitmap!!.asImageBitmap(), description, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
        else ProduceArt(Modifier.matchParentSize())
    }
}
