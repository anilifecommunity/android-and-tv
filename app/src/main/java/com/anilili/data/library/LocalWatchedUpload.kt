package com.anilili.data.library

import com.anilili.data.auth.VerifiedTrackerDestination

internal class LocalWatchedUploadReview(val ticket: LibraryWriteTicket, val entries: List<WatchedEntry>,
    val remaining: Int, val destination: VerifiedTrackerDestination) {
    override fun toString() = "LocalWatchedUploadReview"
}
