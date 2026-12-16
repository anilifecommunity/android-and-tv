package com.anilili.data.library

import com.anilili.data.auth.AccountService
import com.anilili.data.auth.SimklAuthManager
import com.anilili.data.auth.TrackerAccountVerifier
import com.anilili.data.auth.VerifiedTrackerDestination
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CancellationException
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

internal class TrackerReviewApproval(val page: TrackerReviewPage, val item: TrackerReviewItem,
    val destination: VerifiedTrackerDestination, val originalAccountMatches: Boolean?) {
    override fun toString() = "TrackerReviewApproval"
}

/** One bounded view over existing private delivery and recovery owners, never a parallel queue. */
internal class TrackerReviewStore(private val database: MediaDatabase, private val runtime: LegacyLibraryRuntime,
    private val currentProfile: () -> String = { Profiles.storageProfileId },
    private val profileGuard: suspend (String, suspend () -> Boolean) -> Boolean = { profile, action -> Profiles.withActiveProfile(profile, action) },
    private val schedule: suspend (TrackerReviewItem, LibraryWriteTicket) -> Unit = { item, ticket -> LibraryStore.retryTrackerReviewItem(item, ticket) },
    private val verifyAccount: suspend (LegacyProgressService) -> VerifiedTrackerDestination = TrackerAccountVerifier::verify,
    private val targetLookup: ((LegacyProgressService) -> LegacyTrackerTarget?)? = null) {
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

    fun connectedTarget(service: LegacyProgressService): LegacyTrackerTarget? = if (targetLookup != null) targetLookup.invoke(service) else when (service) {
        LegacyProgressService.SIMKL -> SimklAuthManager.session()?.takeIf { it.profile == currentProfile() }?.let { LegacyTrackerTarget(service, it.key) }
        else -> service.listService?.let { AccountService.captureSession(it) }?.let { LegacyTrackerTarget(service, it.key) }
    }

    fun canRetry(item: TrackerReviewItem): Boolean = when (item) {
        is TrackerReviewItem.Episode -> (item.delivery.target.service.listService?.let { SettingsStore.completionEnabled(it) }
            ?: SettingsStore.autoSyncAniList.value) && connectedTarget(item.delivery.target.service) == item.delivery.target
        is TrackerReviewItem.Choice -> item.intent.target.service == LegacyProgressService.SIMKL &&
            item.intent.state != LegacyIntentState.PREPARED && connectedTarget(item.intent.target.service) == item.intent.target &&
            (item.intent.operation != "saved" || SettingsStore.syncSavedToAniList.value)
        is TrackerReviewItem.Older -> false // Explicit attribution/reconnect is a different reviewed action.
    }

    fun accountReviewServices(item: TrackerReviewItem): List<LegacyProgressService> = when (item) {
        is TrackerReviewItem.Episode -> listOf(item.delivery.target.service)
        is TrackerReviewItem.Choice -> listOf(LegacyProgressService.SIMKL).takeIf { item.intent.target.service == LegacyProgressService.SIMKL }.orEmpty()
        is TrackerReviewItem.Older -> {
            val payload = item.review.receipt.payload
            val valid = payload["valid"]?.jsonPrimitive?.booleanOrNull == true && (payload["animeId"]?.jsonPrimitive?.intOrNull ?: 0) > 0
            val operation = payload["op"]?.jsonPrimitive?.contentOrNull
            val value = payload["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val service = payload["service"]?.jsonPrimitive?.contentOrNull
            if (!valid || operation == "progress" && value.toIntOrNull()?.let { it > 0 } != true) emptyList()
            else if (service == "SIMKL" && (operation == "progress" || operation != null && validTrackerIntent(operation, value))) listOf(LegacyProgressService.SIMKL)
            else if (operation == "progress") when (service) {
                "ANILIST" -> listOf(LegacyProgressService.ANILIST)
                "MAL" -> listOf(LegacyProgressService.MAL)
                "LIST_UNKNOWN" -> listOf(LegacyProgressService.ANILIST, LegacyProgressService.MAL)
                else -> emptyList()
            } else emptyList()
        }
    }

    private fun originalTarget(item: TrackerReviewItem): LegacyTrackerTarget? = when (item) {
        is TrackerReviewItem.Episode -> item.delivery.target
        is TrackerReviewItem.Choice -> item.intent.target
        is TrackerReviewItem.Older -> item.review.receipt.loginKey?.let { identity ->
            LegacyProgressService.entries.singleOrNull { it.name == item.review.receipt.payload["service"]?.jsonPrimitive?.contentOrNull }
                ?.let { LegacyTrackerTarget(it, identity) }
        }
    }

    /** Fetch current identity outside the profile/SQL locks; showing this result is not approval. */
    suspend fun reviewAccount(page: TrackerReviewPage, item: TrackerReviewItem, service: LegacyProgressService): TrackerReviewApproval {
        requireSelected(page, item)
        require(service in accountReviewServices(item))
        runtime.awaitReady(page.ticket)
        val destination = verifyAccount(service)
        destination.requireCurrent()
        check(destination.target.service == service && connectedTarget(service) == destination.target) { "The linked account changed. Review it again." }
        val oldProof = runtime.inspect(page.ticket) { originalTarget(item)?.let { verifiedTrackerAccount(it) } }
        runtime.mutate(page.ticket) { account ->
            destination.requireCurrent()
            recordVerifiedTrackerAccount(account, destination.target, destination.accountHash)
            destination.requireCurrent()
        }
        return TrackerReviewApproval(page, item, destination, oldProof?.let { it == destination.accountHash })
    }

    /** Called only after the UI confirms the named recipient/profile. No provider POST in this transaction. */
    suspend fun confirmAccount(approval: TrackerReviewApproval): Boolean = profileGuard(approval.page.ticket.profile) {
        val page = approval.page; val item = approval.item; val destination = approval.destination
        requireSelected(page, item)
        destination.requireCurrent()
        check(destination.target.service in accountReviewServices(item) && connectedTarget(destination.target.service) == destination.target)
        val queued = runtime.mutate(page.ticket) { account ->
            destination.requireCurrent()
            val target = destination.target
            val result: TrackerReviewItem? = when (item) {
                is TrackerReviewItem.Episode -> if (reassignLegacyProgress(account, item.delivery, target))
                    TrackerReviewItem.Episode(item.title, requireNotNull(legacyProgressDelivery(item.delivery.event.id, target))) else null
                is TrackerReviewItem.Choice -> if (reassignLegacyTrackerIntent(account, item.intent, target)) {
                    cancelLegacyProgress(account, target, item.intent.animeId)
                    TrackerReviewItem.Choice(item.title, requireNotNull(legacyTrackerIntent(item.intent.id, target)))
                } else null
                is TrackerReviewItem.Older -> if (!transferTrackerWork(item.review)) null else {
                    val payload = item.review.receipt.payload
                    val id = payload.getValue("animeId").jsonPrimitive.int
                    val operation = payload.getValue("op").jsonPrimitive.content
                    val value = payload.getValue("value").jsonPrimitive.content
                    if (operation == "progress") {
                        val progress = value.toInt()
                        val total = payload["totalEpisodes"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                        val event = requireNotNull(queueLegacyProgress(account, id, "legacy-episode:$progress", progress, total,
                            listOf(target), LegacyProgressOrigin.REVIEW))
                        TrackerReviewItem.Episode(item.title, requireNotNull(legacyProgressDelivery(event, target)))
                    } else {
                        val intent = queueLegacyTrackerIntent(account, id, target, operation, value)
                        if (operation != "saved") cancelLegacyProgress(account, target, id)
                        TrackerReviewItem.Choice(item.title, intent)
                    }
                }
            }
            if (result != null) recordVerifiedTrackerAccount(account, target, destination.accountHash)
            destination.requireCurrent()
            result
        }
        if (queued != null) requestWakeup(queued, page.ticket)
        queued != null
    }

    private suspend fun requestWakeup(item: TrackerReviewItem, ticket: LibraryWriteTicket) {
        try { schedule(item, ticket) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { DiagnosticsLog.throwable("Approved tracker update remains durable while scheduling failed", error) }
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
        if (changed) requestWakeup(item, page.ticket)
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
