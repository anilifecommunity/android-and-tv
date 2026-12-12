package com.anilili.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.PlaceholderDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource

/** A cache miss must fail instead of waiting for the network fence held by the remux itself. */
@OptIn(UnstableApi::class)
internal fun cacheOnlyExportSourceFactory(cache: Cache): DataSource.Factory = CacheDataSource.Factory()
    .setCache(cache)
    .setUpstreamDataSourceFactory(PlaceholderDataSource.FACTORY)
    .setCacheWriteDataSinkFactory(null)
