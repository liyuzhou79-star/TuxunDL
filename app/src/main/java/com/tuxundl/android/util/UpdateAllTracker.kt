package com.tuxundl.android.util

import java.util.UUID

/**
 * "Update all profiles" batch tracker.
 *
 * Written for the profiles screen in 1.3.5 and extracted in 1.4.1 so
 * the home screen's long-press quick menu can run the very same
 * batch: while a batch is running, the per-profile update callbacks
 * feed this tracker instead of popping an individual snackbar for
 * every profile; when the last one lands (including the display-name
 * lookups for the failures), [onFinished] fires exactly once with
 * the success count and the failed profiles' names.
 *
 * Not thread-safe by design: it is only ever touched from the main
 * thread (broadcast callbacks and the activities' event loops).
 */
class UpdateAllTracker(
    private val onFinished: (
        succeeded: Int,
        failedNames: List<String>,
        pruneMessages: List<String>,
    ) -> Unit,
) {
    private var pending: MutableSet<UUID>? = null
    private var succeeded = 0
    private val failedNames = mutableListOf<String>()

    /**
     * Skip summaries from batch members that imported with bad
     * nodes pruned (1.7.50); folded into the one summary snackbar
     * instead of popping one per profile.
     */
    private val pruneMessages = mutableListOf<String>()

    /**
     * Failed batch members whose display name is still being looked
     * up. A set, not a counter (#154): a duplicate failure callback
     * for the same profile must not drive the count negative or
     * finish the batch early.
     */
    private val awaitingNames = mutableSetOf<UUID>()

    /** True while a batch is running. */
    val isActive: Boolean
        get() = pending != null

    /**
     * Start tracking a batch over [targets]. An empty target list
     * leaves the tracker idle: no summary will follow.
     */
    fun begin(targets: Collection<UUID>) {
        if (targets.isEmpty()) {
            pending = null
            return
        }

        pending = targets.toMutableSet()
        succeeded = 0
        failedNames.clear()
        pruneMessages.clear()
        awaitingNames.clear()
    }

    /** Give up on the current batch (firing the updates failed midway). */
    fun abandon() {
        pending = null
        awaitingNames.clear()
    }

    /** Feed a successful update; true when [uuid] was a batch member. */
    fun onCompleted(uuid: UUID, pruneMessage: String? = null): Boolean {
        if (pending?.remove(uuid) != true) return false

        succeeded++
        if (!pruneMessage.isNullOrBlank()) {
            pruneMessages += pruneMessage
        }
        finishIfDone()
        return true
    }

    /**
     * Feed a failed update; true when [uuid] was a batch member. The
     * caller then looks the display name up and reports it through
     * [onFailureNameResolved].
     */
    fun onFailed(uuid: UUID): Boolean {
        if (pending?.remove(uuid) != true) return false

        awaitingNames += uuid
        return true
    }

    /** Pair with [onFailed]: record the looked-up name (uuid when unknown). */
    fun onFailureNameResolved(uuid: UUID, name: String?) {
        // #154: only the first report for a failed member counts;
        // repeats (or a late report after abandon/finish) are
        // ignored instead of corrupting the summary.
        if (!awaitingNames.remove(uuid)) return

        failedNames += name ?: uuid.toString()
        finishIfDone()
    }

    private fun finishIfDone() {
        val current = pending ?: return
        if (current.isNotEmpty() || awaitingNames.isNotEmpty()) return

        pending = null
        val done = succeeded
        val failed = failedNames.toList()
        val pruned = pruneMessages.toList()
        succeeded = 0
        failedNames.clear()
        pruneMessages.clear()

        onFinished(done, failed, pruned)
    }
}
