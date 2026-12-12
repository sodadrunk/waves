package io.waves.data

import app.cash.sqldelight.db.SqlDriver
import io.waves.data.db.WavesDatabase
import io.waves.refresh.DigestState
import io.waves.refresh.DigestStore
import io.waves.refresh.FeedPlan
import io.waves.refresh.RefreshPlanStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * One JSON value in the `setting` table (key [key]); shares the library's driver. Local only (not synced). A value
 * that is missing or doesn't read gives [default].
 */
private class SettingJson<T>(
    driver: SqlDriver,
    private val key: String,
    private val serializer: KSerializer<T>,
    private val default: T,
    private val ioContext: CoroutineContext,
) {
    private val queries = WavesDatabase(driver).settingQueries

    suspend fun load(): T = withContext(ioContext) {
        queries.get(key).executeAsOneOrNull()?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: default
    }

    /** Stores [value] unless it is stored already: a write wakes everything that watches the `setting` table. */
    suspend fun save(value: T) {
        withContext(ioContext) {
            val encoded = json.encodeToString(serializer, value)
            if (queries.get(key).executeAsOneOrNull() != encoded) queries.put(key, encoded)
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/** [RefreshPlanStore] in the `setting` table: when each feed is next due. */
class SqlRefreshPlanStore(driver: SqlDriver, ioContext: CoroutineContext = Dispatchers.IO) : RefreshPlanStore {
    private val stored = SettingJson(driver, "refreshPlan", MapSerializer(String.serializer(), FeedPlan.serializer()), emptyMap(), ioContext)
    override suspend fun load(): Map<String, FeedPlan> = stored.load()
    override suspend fun save(plans: Map<String, FeedPlan>) = stored.save(plans)
}

/** [DigestStore] in the `setting` table: the new episodes held for the day's summary. */
class SqlDigestStore(driver: SqlDriver, ioContext: CoroutineContext = Dispatchers.IO) : DigestStore {
    private val stored = SettingJson(driver, "newEpisodeDigest", DigestState.serializer(), DigestState(), ioContext)
    override suspend fun load(): DigestState = stored.load()
    override suspend fun save(state: DigestState) = stored.save(state)
}
