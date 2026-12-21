package com.anilili.ui.sources

import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourcePageImage
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.*

/** The browser owns route/visibility invalidation; only guarded local bytes reach Coil. */
@Composable
internal fun SourceArtwork(image: SourcePageImage, modifier: Modifier, account: AccountScope? = null,
    decodeWidth: Int = 256, decodeHeight: Int = 384) {
    require(decodeWidth in 1..1024 && decodeHeight in 1..1024 && decodeWidth * decodeHeight <= 1024 * 1024)
    val context = LocalContext.current
    val drawable by produceState<Drawable?>(null, image, account, decodeWidth, decodeHeight) {
        value = null
        try {
            val decoded = withContext(Dispatchers.IO) {
                account?.let { AppGraph.requireReadingAccount(it) }
                AppGraph.sourceImages.load(image).use { staged ->
                    val request = ImageRequest.Builder(context).data(staged.file).size(decodeWidth, decodeHeight).allowHardware(false)
                        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
                    (context.imageLoader.execute(request) as? SuccessResult)?.drawable
                }
            }
            AppGraph.sourceSessions.requireCurrent(requireNotNull(image.authority))
            account?.let { AppGraph.requireReadingAccount(it) }
            currentCoroutineContext().ensureActive()
            value = decoded
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = null }
    }
    val model = remember(context, drawable) {
        ImageRequest.Builder(context).data(drawable).memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).build()
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (drawable != null) AsyncImage(model, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}
