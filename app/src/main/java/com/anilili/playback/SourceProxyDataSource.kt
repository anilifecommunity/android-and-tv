package com.anilili.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException

/** Guard before Media3 chooses a network, cache or local-file implementation. */
@UnstableApi
internal class SourceProxyDataSource(private val upstream: DataSource, private val key: String) : DataSource by upstream {
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        return guarded {
            close()
            LocalStreamProxy.requireSourceUri(key, dataSpec.uri.toString())
            val length = upstream.open(dataSpec)
            LocalStreamProxy.checkSourceSession(key)
            opened = true
            length
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = guarded {
        if (!opened) throw IOException()
        LocalStreamProxy.checkSourceSession(key)
        val count = upstream.read(buffer, offset, length)
        LocalStreamProxy.checkSourceSession(key)
        count
    }

    private inline fun <T> guarded(action: () -> T): T = try { action() } catch (_: Exception) {
        runCatching { close() }
        throw IOException("Source playback resource unavailable")
    }

    override fun close() {
        opened = false
        upstream.close()
    }
}
