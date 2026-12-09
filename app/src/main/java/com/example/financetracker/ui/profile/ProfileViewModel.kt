package com.example.financetracker.ui.profile


import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.financetracker.data.prefs.UiPrefs
import com.example.financetracker.domain.model.Money
import com.example.financetracker.domain.repo.CategoryRepository
import com.example.financetracker.domain.repo.TransactionRepository
import com.example.financetracker.domain.session.SessionRepository
import com.example.financetracker.domain.session.SessionState
import com.example.financetracker.domain.session.SyncController
import com.example.financetracker.domain.session.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

data class ProfileUiState(
    val session: SessionState = SessionState.Guest,
    val sync: SyncStatus = SyncStatus.Disabled,
    val totalEntries: Int = 0,
    val monthEntries: Int = 0,
    /** Consecutive days with at least one entry, ending today (or yesterday). */
    val streak: Int = 0,
    val categoryCount: Int = 0,
    val allowance: Money? = null,
    val signingIn: Boolean = false,
    val signInError: String? = null,
    val message: String? = null,
    /** Backing up before sign-out. */
    val signingOut: Boolean = false,
    /** Sign-out paused: these changes could not be backed up. */
    val unsyncedSignOut: UnsyncedSignOut? = null,
)

private data class Transient(
    val signingIn: Boolean = false,
    val signInError: String? = null,
    val message: String? = null,
    /** Backing up before sign-out. */
    val signingOut: Boolean = false,
    /** Sign-out paused: these changes could not be backed up. */
    val unsyncedSignOut: UnsyncedSignOut? = null,
)

class ProfileViewModel(
    transactions: TransactionRepository,
    categories: CategoryRepository,
    private val session: SessionRepository,
    private val sync: SyncController,
    private val prefs: UiPrefs,
    private val today: LocalDate = LocalDate.now(),
) : ViewModel() {

    private val transient = MutableStateFlow(Transient())

    private val stats = combine(transactions.observe(), categories.observeAll()) { list, cats ->
        val month = YearMonth.from(today)
        val days = list.map { it.occurredOn }.toSet()
        var streak = 0
        var day = if (today in days) today else today.minusDays(1)
        while (day in days) {
            streak++
            day = day.minusDays(1)
        }
        Triple(list.size, list.count { YearMonth.from(it.occurredOn) == month }, streak) to cats.size
    }

    val state: StateFlow<ProfileUiState> = combine(
        session.session,
        sync.status,
        stats,
        prefs.allowance,
        transient,
    ) { s, syncStatus, (counts, catCount), allowance, t ->
        ProfileUiState(
            session = s,
            sync = syncStatus,
            totalEntries = counts.first,
            monthEntries = counts.second,
            streak = counts.third,
            categoryCount = catCount,
            allowance = allowance,
            signingIn = t.signingIn,
            signInError = t.signInError,
            message = t.message,
            signingOut = t.signingOut,
            unsyncedSignOut = t.unsyncedSignOut,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ProfileUiState())

    fun signIn(username: String, password: String) =
        authenticate("Sign-in failed") { session.signInWithPassword(username, password) }

    fun signUp(username: String, password: String, displayName: String?) =
        authenticate("Couldn't create the account") { session.signUpWithPassword(username, password, displayName) }

    private fun authenticate(fallback: String, call: suspend () -> Result<*>) {
        if (transient.value.signingIn) return
        transient.update { Transient(signingIn = true) }
        viewModelScope.launch {
            val result = call()
            transient.update {
                Transient(signInError = result.exceptionOrNull()?.let { e -> e.message ?: fallback })
            }
        }
    }

    fun clearSignInError() = transient.update { it.copy(signInError = null) }

    // fun signInWithGoogle(activity: Activity) { ... }  // parked with Google sign-in

    /**
     * Backs up first. Removing entries with changes that couldn't be backed up would lose them, so that
     * case stops and asks ([ProfileUiState.unsyncedSignOut]); [force] signs out anyway.
     */
    fun signOut(wipeLocal: Boolean, force: Boolean = false) {
        if (transient.value.signingOut) return
        viewModelScope.launch {
            try {
                transient.update { it.copy(signingOut = true, unsyncedSignOut = null) }
                if (!force && wipeLocal && state.value.session is SessionState.SignedIn) {
                    val pending = session.backUpBeforeSignOut()
                    if (pending > 0) {
                        transient.update { it.copy(signingOut = false, unsyncedSignOut = UnsyncedSignOut(pending, wipeLocal)) }
                        return@launch
                    }
                } else if (!force && state.value.session is SessionState.SignedIn) {
                    session.backUpBeforeSignOut() // kept entries upload on the next sign-in anyway
                }
                session.signOut(wipeLocal)
                transient.update { it.copy(signingOut = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                transient.update { it.copy(signingOut = false, message = "Sign-out failed: ${e.message ?: "unknown error"}") }
            }
        }
    }

    fun dismissUnsyncedSignOut() = transient.update { it.copy(unsyncedSignOut = null) }

    fun syncNow() = sync.syncNow()

    fun setAllowance(value: Money?) {
        viewModelScope.launch { prefs.setAllowance(value) }
    }
}

/** [count] local changes weren't backed up when the user chose to sign out and remove entries. */
data class UnsyncedSignOut(val count: Int, val wipeLocal: Boolean)
