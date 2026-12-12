package io.waves.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.waves.data.db.WavesDatabase
import io.waves.model.Episode
import io.waves.model.Podcast
import io.waves.refresh.DigestState
import io.waves.refresh.FeedPlan
import io.waves.refresh.PodcastUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SqlRefreshStoresTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { WavesDatabase.Schema.create(it) }
    private val queries = WavesDatabase(driver).settingQueries

    @AfterTest fun close() = driver.close()

    @Test fun feedPlansAreKeptAcrossLaunchesBesideTheSettings() = runBlocking {
        val settings = SqlSettingsStore(driver, Dispatchers.IO)
        settings.update { it.copy(skipBackSeconds = 5) }
        val plans = mapOf("https://a/feed" to FeedPlan(nextCheckAt = 5_000), "https://b/feed" to FeedPlan(9_000, failures = 2))
        assertEquals(emptyMap(), SqlRefreshPlanStore(driver).load())
        SqlRefreshPlanStore(driver).save(plans)

        assertEquals(plans, SqlRefreshPlanStore(driver).load())
        assertEquals(5, SqlSettingsStore(driver, Dispatchers.IO).settings.value.skipBackSeconds)
    }

    @Test fun theHeldSummaryIsKeptAcrossLaunches() = runBlocking {
        val podcast = Podcast("https://a/feed", "Alpha", artworkUrl = "https://a/art.jpg")
        val held = DigestState(
            held = listOf(PodcastUpdate(podcast, listOf(Episode("g1", podcast.feedUrl, "One", "https://a/1.mp3", publishedAtEpochMs = 7)))),
            sentAtEpochMs = 1_000,
        )
        assertEquals(DigestState(), SqlDigestStore(driver).load())
        SqlDigestStore(driver).save(held)
        assertEquals(held, SqlDigestStore(driver).load())
    }

    @Test fun aValueThatDoesNotReadCountsAsNone() = runBlocking {
        queries.put("refreshPlan", "not json")
        queries.put("newEpisodeDigest", """{"held":"?"}""")
        assertEquals(emptyMap(), SqlRefreshPlanStore(driver).load())
        assertEquals(DigestState(), SqlDigestStore(driver).load())
    }
}
