package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.DataStore
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.storage_api.ProfileRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** [ProfileRepository] over the profile file. Every change is one atomic DataStore update. */
internal class DataStoreProfileRepository(private val store: DataStore<List<ServerProfile>>) : ProfileRepository {
    override fun observe(): Flow<List<ServerProfile>> = store.data.map { it.sorted() }

    override suspend fun list(): List<ServerProfile> = store.data.first().sorted()

    override suspend fun save(profile: ServerProfile) {
        mutate { profiles -> profiles.filterNot { it.id == profile.id } + profile }
    }

    override suspend fun update(id: ServerProfileId, transform: (ServerProfile) -> ServerProfile?): ServerProfile? {
        var saved: ServerProfile? = null
        mutate { profiles ->
            saved = profiles.firstOrNull { it.id == id }?.let(transform)
            val next = saved ?: return@mutate profiles
            require(next.id == id)
            profiles.filterNot { it.id == id } + next
        }
        return saved
    }

    override suspend fun delete(id: ServerProfileId) {
        mutate { profiles -> profiles.filterNot { it.id == id } }
    }

    override suspend fun deleteIfUnchanged(expected: ServerProfile): Boolean {
        var removed = false
        mutate { profiles ->
            removed = expected in profiles
            if (removed) profiles - expected else profiles
        }
        return removed
    }

    /** For `deleteAllData`. */
    suspend fun clear() {
        mutate { emptyList() }
    }

    private suspend fun mutate(transform: suspend (List<ServerProfile>) -> List<ServerProfile>) {
        currentCoroutineContext().ensureActive()
        // DataStore's writer can outlive a cancelled caller. Wait for its result so secret cleanup
        // cannot read the old profile while a new reference is still being committed.
        withContext(NonCancellable) { store.updateData(transform) }
    }

    private fun List<ServerProfile>.sorted() = sortedWith(ProfileRepository.MOST_RECENTLY_USED_FIRST)
}
