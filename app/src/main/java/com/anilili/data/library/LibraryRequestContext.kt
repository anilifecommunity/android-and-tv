package com.anilili.data.library

import com.anilili.data.storage.LegacyTrackerIntent
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class LibraryRequestContext(val ticket: LibraryWriteTicket?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LibraryRequestContext>
}

internal class PreparedTrackerIntent(val ticket: LibraryWriteTicket, val intent: LegacyTrackerIntent) {
    override fun toString() = "PreparedTrackerIntent"
}
