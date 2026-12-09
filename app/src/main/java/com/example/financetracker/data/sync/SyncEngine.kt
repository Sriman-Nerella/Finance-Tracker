package com.example.financetracker.data.sync

import com.example.financetracker.data.db.AppDatabase
import com.example.financetracker.data.db.CategoryEntity
import com.example.financetracker.data.db.RecurringEntity
import com.example.financetracker.data.db.TransactionEntity
import com.example.financetracker.data.prefs.SessionMode
import com.example.financetracker.data.prefs.SessionStore
import com.example.financetracker.data.prefs.ThemeMode
import com.example.financetracker.data.prefs.UiPrefs
import com.example.financetracker.data.remote.ProfileSettingsRow
import com.example.financetracker.data.remote.RemoteDataSource
import com.example.financetracker.data.remote.normalizeTimestamp
import com.example.financetracker.data.remote.toEntity
import com.example.financetracker.data.remote.toRow
import android.util.Log
import com.example.financetracker.data.remote.SessionMissingException
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant

/**
 * Push dirty rows, pull rows changed on the server since the stored cursor, merge last-write-wins on updatedAt.
 * Soft-deleted rows are ordinary rows (deletedAt set), so deletions sync the same way.
 */
class SyncEngine(
    private val db: AppDatabase,
    private val remote: RemoteDataSource,
    private val store: SessionStore,
    private val clock: Clock = Clock.systemUTC(),
    /** Runs after a successful pull (adds recurring occurrences that are now due). */
    private val afterPull: suspend () -> Unit = {},
    /** Allowance + theme, kept on the profile row. Null in tests. */
    private val settings: UiPrefs? = null,
) {
    private val mutex = Mutex()

    suspend fun sync(): Result<Unit> = mutex.withLock {
        try {
            val s = store.snapshot()
            val userId = s.userId
            if (s.mode != SessionMode.SIGNED_IN || userId == null) {
                return Result.failure(IllegalStateException("Not signed in"))
            }
            remote.ensureSession()
            push(userId)
            pull(userId, s.lastPulledCategoriesAt, s.lastPulledTransactionsAt)
            // Last, so a server without the recurring table yet still syncs categories and transactions.
            syncRecurring(userId, s.lastPulledRecurringAt)
            syncSettings(userId)
            // Pulled entries may have occurrences that are due on this device.
            afterPull()
            store.recordSyncSuccess(clock.millis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Sync failed", e)
            store.recordSyncFailure(userMessage(e), clock.millis())
            Result.failure(e)
        }
    }

    /** One short sentence for the Backup row; the full error only goes to the log. */
    private fun userMessage(e: Exception): String = when (e) {
        is SessionMissingException -> "Your sign-in has expired. Sign out and sign in again to resume backup."
        is HttpRequestException, is HttpRequestTimeoutException, is IOException ->
            "No internet connection. Backup will retry automatically."
        is RestException -> when (e.statusCode) {
            401, 403 -> "Couldn't confirm your sign-in. Tap Back up now to try again."
            in 500..599 -> "The backup server is having trouble. Backup will retry automatically."
            else -> "Something went wrong. Backup will retry automatically."
        }
        else -> "Something went wrong. Backup will retry automatically."
    }

    private suspend fun push(userId: String) {
        val cats = db.categoryDao()
        val txs = db.transactionDao()

        // Seeded defaults have updatedAt == 0 and were never edited: don't let them overwrite cloud rows.
        val (seeded, dirtyCats) = cats.dirty().partition { it.updatedAt <= 0L }
        seeded.forEach { cats.markClean(it.id, it.updatedAt) }
        dirtyCats.chunked(BATCH).forEach { chunk ->
            remote.upsertCategories(chunk.map { it.toRow(userId) })
            chunk.forEach { cats.markClean(it.id, it.updatedAt) }
        }

        txs.dirty().chunked(BATCH).forEach { chunk ->
            remote.upsertTransactions(chunk.map { it.toRow(userId) })
            chunk.forEach { txs.markClean(it.id, it.updatedAt) }
        }
    }

    private suspend fun pull(userId: String, catCursor: String?, txCursor: String?) {
        val cats = db.categoryDao()
        val txs = db.transactionDao()

        val remoteCats = remote.fetchCategories(catCursor)
        if (remoteCats.isNotEmpty()) {
            val local = cats.getByIds(remoteCats.map { it.id }).associateBy { it.id }
            val merged = remoteCats.mapNotNull { resolveCategory(local[it.id], it.toEntity(userId)) }
            if (merged.isNotEmpty()) cats.upsertAll(merged)
            store.setCursors(transactions = null, categories = maxCursor(remoteCats.map { it.serverUpdatedAt }))
        }

        val remoteTxs = remote.fetchTransactions(txCursor)
        if (remoteTxs.isNotEmpty()) {
            val local = txs.getByIds(remoteTxs.map { it.id }).associateBy { it.id }
            val merged = remoteTxs.mapNotNull { resolve(local[it.id], it.toEntity(userId)) }
            merged.chunked(BATCH).forEach { txs.upsertAll(it) }
            store.setCursors(transactions = maxCursor(remoteTxs.map { it.serverUpdatedAt }), categories = null)
        }
    }

    private suspend fun syncRecurring(userId: String, cursor: String?) {
        val dao = db.recurringDao()
        dao.dirty().chunked(BATCH).forEach { chunk ->
            remote.upsertRecurring(chunk.map { it.toRow(userId) })
            chunk.forEach { dao.markClean(it.id, it.updatedAt) }
        }
        val pulled = remote.fetchRecurring(cursor)
        if (pulled.isNotEmpty()) {
            val local = dao.getByIds(pulled.map { it.id }).associateBy { it.id }
            val merged = pulled.mapNotNull { resolveRecurring(local[it.id], it.toEntity(userId)) }
            if (merged.isNotEmpty()) dao.upsertAll(merged)
            store.setRecurringCursor(maxCursor(pulled.map { it.serverUpdatedAt }))
        }
    }

    private fun maxCursor(stamps: List<String>): String =
        stamps.map { Instant.parse(it.normalizeTimestamp()) }.max().toString()

    /**
     * Allowance + theme on the profile row. Newest change wins; settings set before this feature existed
     * (no timestamp) are uploaded when the account has none yet.
     */
    private suspend fun syncSettings(userId: String) {
        val prefs = settings ?: return
        val local = prefs.syncedSettings()
        val remoteRow = remote.fetchSettings(userId) ?: return // no profile row (non-username account)
        val remoteAt = remoteRow.settingsUpdatedAt
        val localHasValues = local.allowanceMinor != null || local.themeMode != null
        when {
            remoteAt != null && remoteAt > local.updatedAt -> prefs.applyRemoteSettings(
                allowanceMinor = remoteRow.allowanceMinor,
                themeMode = remoteRow.themeMode?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } },
                updatedAt = remoteAt,
            )
            local.dirty || (remoteAt == null && localHasValues) -> {
                val at = local.updatedAt.takeIf { it > 0 } ?: clock.millis()
                remote.updateSettings(userId, ProfileSettingsRow(local.allowanceMinor, local.themeMode?.name, at))
                prefs.markSettingsClean(local.updatedAt)
            }
        }
    }

    /** Local changes not yet backed up: entries, custom categories, recurring entries and settings. */
    suspend fun pendingChanges(): Int {
        val cats = db.categoryDao().dirty().count { it.updatedAt > 0L }
        val txs = db.transactionDao().dirty().size
        val rec = db.recurringDao().dirty().size
        val set = if (settings?.syncedSettings()?.dirty == true) 1 else 0
        return cats + txs + rec + set
    }

    private companion object {
        const val TAG = "SyncEngine"
        const val BATCH = 200
    }
}

/**
 * Last-write-wins merge. Returns the row to write locally (always dirty=false), or null to keep local as is.
 * - no local row -> take remote
 * - remote strictly newer -> take remote (even over a dirty local edit: that edit is older)
 * - otherwise (local newer or equal) -> keep local; if dirty it will be pushed next sync
 */
internal fun resolve(local: TransactionEntity?, remote: TransactionEntity): TransactionEntity? = when {
    local == null -> remote.copy(dirty = false)
    remote.updatedAt > local.updatedAt -> remote.copy(dirty = false)
    else -> null
}

internal fun resolveCategory(local: CategoryEntity?, remote: CategoryEntity): CategoryEntity? = when {
    local == null -> remote.copy(dirty = false)
    remote.updatedAt > local.updatedAt -> remote.copy(dirty = false)
    else -> null
}

internal fun resolveRecurring(local: RecurringEntity?, remote: RecurringEntity): RecurringEntity? = when {
    local == null -> remote.copy(dirty = false)
    remote.updatedAt > local.updatedAt -> remote.copy(dirty = false)
    else -> null
}
