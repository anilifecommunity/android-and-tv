package com.anilili.data.extensions.fixture

import android.app.Application
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CompletableDeferred

/** Parent-loader communication for JVM fixtures only. Never included in the application. */
object MihonFixtureCapture {
    @Volatile var application: Application? = null
    @Volatile var foreign: Source? = null
    @Volatile var idOverride: Long? = null
    @Volatile var searchEntered: CompletableDeferred<Unit>? = null
    @Volatile var searchGate: CompletableDeferred<Unit>? = null
    @Volatile var imageEntered: CompletableDeferred<Unit>? = null
    @Volatile var imageGate: CompletableDeferred<Unit>? = null
    @Volatile var imageBytes: ByteArray = byteArrayOf()
    val imageRequests = java.util.concurrent.ConcurrentLinkedQueue<String>()
    val imageBodiesClosed = java.util.concurrent.atomic.AtomicInteger()
    val imageUrlsResolved = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var imageRevision: Int = 0
    @Volatile var reversePages: Boolean = false
    @Volatile var filtersEntered: CompletableDeferred<Unit>? = null
    @Volatile var filtersGate: CompletableDeferred<Unit>? = null
    @Volatile var pagesEntered: CompletableDeferred<Unit>? = null
    @Volatile var pagesGate: CompletableDeferred<Unit>? = null
    val filtersSeen = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.serialization.json.JsonObject>()
}
