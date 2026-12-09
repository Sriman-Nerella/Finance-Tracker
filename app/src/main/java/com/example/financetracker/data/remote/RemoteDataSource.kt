package com.example.financetracker.data.remote

import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order

/** Thin PostgREST wrapper. RLS scopes every query to the signed-in user. */
class RemoteDataSource(private val supabase: SupabaseProvider) {

    private val postgrest get() = supabase.client.postgrest

    /**
     * Makes sure requests carry the user's token. On a cold start (e.g. a background sync) Auth is still
     * loading the saved session, and anything sent before that goes out with only the anon key, which RLS
     * rejects with "permission denied". A refresh that failed while offline is retried here too.
     */
    suspend fun ensureSession() {
        val auth = supabase.client.auth
        auth.awaitInitialization()
        if (auth.sessionStatus.value is SessionStatus.RefreshFailure) auth.refreshCurrentSession()
        if (auth.currentAccessTokenOrNull() == null) throw SessionMissingException()
    }

    /** Settings stored on the profile row, or null when the user has no profile row. */
    suspend fun fetchSettings(userId: String): ProfileSettingsRow? =
        postgrest.from("profiles").select(Columns.list("allowance_minor", "theme_mode", "settings_updated_at")) {
            filter { eq("id", userId) }
        }.decodeSingleOrNull<ProfileSettingsRow>()

    suspend fun updateSettings(userId: String, row: ProfileSettingsRow) {
        postgrest.from("profiles").update(row) { filter { eq("id", userId) } }
    }

    suspend fun upsertTransactions(rows: List<TransactionRow>) {
        if (rows.isEmpty()) return
        postgrest.from("transactions").upsert(rows) // PK (user_id, id) is the conflict target
    }

    suspend fun upsertCategories(rows: List<CategoryRow>) {
        if (rows.isEmpty()) return
        postgrest.from("categories").upsert(rows)
    }

    suspend fun upsertRecurring(rows: List<RecurringRow>) {
        if (rows.isEmpty()) return
        postgrest.from(RECURRING_TABLE).upsert(rows)
    }

    /** All rows with server_updated_at > [since] (null = everything), ascending, fetched page by page. */
    suspend fun fetchTransactions(since: String?, pageSize: Int = PAGE): List<TransactionPull> {
        val out = ArrayList<TransactionPull>()
        var from = 0L
        while (true) {
            val page = postgrest.from("transactions").select {
                filter { if (since != null) gt("server_updated_at", since) }
                order("server_updated_at", Order.ASCENDING)
                order("id", Order.ASCENDING)
                range(from, from + pageSize - 1)
            }.decodeList<TransactionPull>()
            out += page
            if (page.size < pageSize) break
            from += pageSize
        }
        return out
    }

    suspend fun fetchCategories(since: String?, pageSize: Int = PAGE): List<CategoryPull> {
        val out = ArrayList<CategoryPull>()
        var from = 0L
        while (true) {
            val page = postgrest.from("categories").select {
                filter { if (since != null) gt("server_updated_at", since) }
                order("server_updated_at", Order.ASCENDING)
                order("id", Order.ASCENDING)
                range(from, from + pageSize - 1)
            }.decodeList<CategoryPull>()
            out += page
            if (page.size < pageSize) break
            from += pageSize
        }
        return out
    }

    suspend fun fetchRecurring(since: String?, pageSize: Int = PAGE): List<RecurringPull> {
        val out = ArrayList<RecurringPull>()
        var from = 0L
        while (true) {
            val page = postgrest.from(RECURRING_TABLE).select {
                filter { if (since != null) gt("server_updated_at", since) }
                order("server_updated_at", Order.ASCENDING)
                order("id", Order.ASCENDING)
                range(from, from + pageSize - 1)
            }.decodeList<RecurringPull>()
            out += page
            if (page.size < pageSize) break
            from += pageSize
        }
        return out
    }

    private companion object {
        const val PAGE = 500
        const val RECURRING_TABLE = "recurring_transactions"
    }
}

/** Signed in locally, but Supabase has no usable session for this user. */
class SessionMissingException : IllegalStateException("No Supabase session")
