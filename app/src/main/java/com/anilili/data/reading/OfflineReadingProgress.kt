package com.anilili.data.reading

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** These callbacks hold stores and primitive owner flows, never a retiring view model or archive. */
internal fun offlineImageProgressWriter(scope: CoroutineScope, progress: ReadingProgressStore,
    profile: StateFlow<String?>, epoch: StateFlow<Long>, inventory: ReadingProgressWriters): ReadingProgressWriter<ImageProgressMark> =
    ReadingProgressWriter(scope, accept = { it.stamp == (profile.value to epoch.value) && it.account.profileId == (profile.value ?: "default") },
        save = {
            progress.save(it.profileId, it.media, it.unitId, it.page, it.total, privateSession = it.privateSession,
                pageFraction = it.fraction, pageId = it.pageId, account = it.account, history = it.history, origin = it.origin)
        }, failed = {}, inventory = inventory)

internal fun offlineNovelProgressWriter(scope: CoroutineScope, progress: ReadingProgressStore,
    profile: StateFlow<String?>, epoch: StateFlow<Long>, inventory: ReadingProgressWriters): ReadingProgressWriter<NovelProgressMark> =
    ReadingProgressWriter(scope, accept = { it.stamp == (profile.value to epoch.value) && it.account?.profileId == (profile.value ?: "default") },
        save = {
            progress.save(it.profileId, it.media, it.unitId, it.permille, 1000, privateSession = it.privateSession,
                textOffset = it.offset, textRevision = it.revision, account = it.account, novelImageAnchor = it.imageAnchor,
                history = it.history, origin = it.origin)
        }, failed = {}, inventory = inventory)
