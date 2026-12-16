package com.anilili.data.library

import com.anilili.data.auth.AccountService
import com.anilili.data.auth.SimklAuthManager
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.*

internal enum class TrackerReviewGroup(val label: String) {
    EPISODES("Episode updates"), CHOICES("Saved & status changes"), RETAINED("Older profile updates"), UNASSIGNED("Unassigned older updates")
}

internal sealed interface TrackerReviewItem {
    val key: String
    val title: String
    data class Episode(override val title: String, val delivery: LegacyProgressDelivery) : TrackerReviewItem {
        override val key get() = "episode:${delivery.event.id}:${delivery.target.service}"
    }
    data class Choice(override val title: String, val intent: LegacyTrackerIntent) : TrackerReviewItem {
        override val key get() = "choice:${intent.id}"
    }
    data class Older(override val title: String, val review: TrackerWorkReview) : TrackerReviewItem {
        override val key get() = "older:${review.receipt.workId}"
    }
}

internal class TrackerReviewPage(val ticket: LibraryWriteTicket, val group: TrackerReviewGroup,
    val items: List<TrackerReviewItem>, val next: String?) {
    override fun toString() = "TrackerReviewPage"
}

/** One bounded view over existing private delivery and recovery owners, never a parallel queue. */
internal class TrackerReviewStore(private val database: MediaDatabase, private val runtime: LegacyLibraryRuntime,
    private val currentProfile: () -> String = { Profiles.storageProfileId },
    private val profileGuard: suspend (String, suspend () -> Boolean) -> Boolean = { profile, action -> Profiles.withActiveProfile(profile, action) },
    private val schedule: suspend (TrackerReviewItem, LibraryWriteTicket) -> Unit = { item, ticket -> LibraryStore.retryTrackerReviewItem(item, ticket) }) {
    val changes = combine(database.trackerDeliveryChanges, database.trackerReviewChanges) { delivery, review -> delivery to review }

    private fun MediaDatabase.Transaction.title(animeId: Int): String {
        val ref = legacyAndroidAnimeRef(animeId)
        return entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")?.value?.get("title")?.jsonPrimitive?.contentOrNull
            ?: "Anime #$animeId"
    }

    suspend fun page(group: TrackerReviewGroup, after: String? = null): TrackerReviewPage {
        val ticket = runtime.capture()
        runtime.awaitReady(ticket)
        check(ticket.profile == currentProfile()) { "Profile changed. Reopen pending updates." }
        val (items, next) = when (group) {
            TrackerReviewGroup.EPISODES -> runtime.inspect(ticket) {
                val rows = animeLocalRoleRows("progress-delivery", after, PAGE_SIZE + 1)
                val items = rows.take(PAGE_SIZE).map { row ->
                    val target = LegacyTrackerTarget(LegacyProgressService.valueOf(row.value.getValue("service").jsonPrimitive.content),
                        row.value.getValue("identity").jsonPrimitive.content)
                    val delivery = requireNotNull(legacyProgressDelivery(row.value.getValue("eventId").jsonPrimitive.content, target))
                    TrackerReviewItem.Episode(title(delivery.event.animeId), delivery)
                }
                items to rows.takeIf { it.size > PAGE_SIZE }?.get(PAGE_SIZE - 1)?.key
            }
            TrackerReviewGroup.CHOICES -> runtime.inspect(ticket) {
                val rows = animeLocalRoleRows("tracker-intent", after, PAGE_SIZE + 1)
                rows.take(PAGE_SIZE).map { row -> row.trackerIntent().let { TrackerReviewItem.Choice(title(it.animeId), it) } } to
                    rows.takeIf { it.size > PAGE_SIZE }?.get(PAGE_SIZE - 1)?.key
            }
            TrackerReviewGroup.RETAINED, TrackerReviewGroup.UNASSIGNED -> {
                runtime.inspect(ticket) { Unit }
                val cursor = after?.toLong()?.also { require(it >= 0) } ?: 0L
                val rows = database.trackerWorkReviews(if (group == TrackerReviewGroup.UNASSIGNED) null else ticket.profile, cursor, PAGE_SIZE + 1)
                rows.take(PAGE_SIZE).map { row ->
                    val id = row.receipt.payload["animeId"]?.jsonPrimitive?.intOrNull
                    TrackerReviewItem.Older(id?.takeIf { it > 0 }?.let { "Anime #$it" } ?: "Older update", row)
                } to rows.takeIf { it.size > PAGE_SIZE }?.get(PAGE_SIZE - 1)?.sequence?.toString()
            }
        }
        runtime.awaitReady(ticket)
        return TrackerReviewPage(ticket, group, items, next)
    }

    fun connectedTarget(service: LegacyProgressService): LegacyTrackerTarget? = when (service) {
        LegacyProgressService.SIMKL -> SimklAuthManager.session()?.takeIf { it.profile == currentProfile() }?.let { LegacyTrackerTarget(service, it.key) }
        else -> AccountService.captureSession()?.takeIf { it.service == service.listService }?.let { LegacyTrackerTarget(service, it.key) }
    }

    fun canRetry(item: TrackerReviewItem): Boolean = when (item) {
        is TrackerReviewItem.Episode -> SettingsStore.autoSyncAniList.value && connectedTarget(item.delivery.target.service) == item.delivery.target
        is TrackerReviewItem.Choice -> item.intent.target.service == LegacyProgressService.SIMKL &&
            item.intent.state != LegacyIntentState.PREPARED && connectedTarget(item.intent.target.service) == item.intent.target &&
            (item.intent.operation != "saved" || SettingsStore.syncSavedToAniList.value)
        is TrackerReviewItem.Older -> false // Explicit attribution/reconnect is a different reviewed action.
    }

    private fun requireSelected(page: TrackerReviewPage, item: TrackerReviewItem) {
        check(page.ticket.profile == currentProfile() && item in page.items) { "This review changed. Reload pending updates." }
    }

    suspend fun retry(page: TrackerReviewPage, item: TrackerReviewItem): Boolean = profileGuard(page.ticket.profile) {
        requireSelected(page, item)
        check(canRetry(item)) { "Review the linked account and sync settings before retrying." }
        val changed = runtime.mutate(page.ticket) { account ->
            check(canRetry(item)) { "The linked account changed. Review this update again." }
            when (item) {
                is TrackerReviewItem.Episode -> retryLegacyProgress(account, item.delivery)
                is TrackerReviewItem.Choice -> changeLegacyTrackerIntent(account, item.intent, LegacyIntentState.PENDING, attempt = true)
                is TrackerReviewItem.Older -> false
            }
        }
        if (changed) schedule(item, page.ticket)
        changed
    }

    suspend fun discard(page: TrackerReviewPage, item: TrackerReviewItem): Boolean = profileGuard(page.ticket.profile) {
        requireSelected(page, item)
        when (item) {
            is TrackerReviewItem.Episode -> runtime.mutate(page.ticket) { account -> acknowledgeLegacyProgress(account, item.delivery) }
            is TrackerReviewItem.Choice -> runtime.mutate(page.ticket) { account -> changeLegacyTrackerIntent(account, item.intent, null) }
            is TrackerReviewItem.Older -> {
                check(item.review.receipt.profile == null || item.review.receipt.profile == page.ticket.profile)
                runtime.inspect(page.ticket) { Unit }
                database.discardTrackerWork(item.review)
            }
        }
    }

    companion object { const val PAGE_SIZE = 40 }
}
