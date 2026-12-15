package com.anilili.playback

import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Keep a cold controller request pending, including its cancellation, until startup is safe. */
internal fun <T> CoroutineScope.startupMediaRequest(
    ready: suspend () -> Unit,
    request: () -> ListenableFuture<T>,
): ListenableFuture<T> {
    val result = SettableFuture.create<T>()
    val job = launch {
        try {
            ready()
            if (!result.isCancelled) result.setFuture(request())
        } catch (cancelled: CancellationException) {
            result.cancel(false)
            throw cancelled
        } catch (error: Exception) { result.setException(error) }
    }
    result.addListener({ if (result.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
    job.invokeOnCompletion { if (it != null) result.cancel(false) }
    return result
}
