package com.tabula.v3.data.cleanup

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Fixed-seed JVM benchmark over synthetic gallery metadata, with no storage queries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class StagedCleanupPerformanceTest {
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")
    private val now = 1_795_435_200_000L
    private val primary = "external_primary"
    private val secondary = "1234-5678"
    private val screenshots = StagedSourceKey(primary, "DCIM/Screenshots/")
    private val secondScreenshots = StagedSourceKey(secondary, "DCIM/Screenshots/")
    private val empty = StagedSourceKey(primary, "Pictures/Empty/")
    private val declared = listOf(screenshots, secondScreenshots, empty)
    private val groupByDay = StagedCleanupRules::class.java
        .getDeclaredMethod("groupByDay", List::class.java, TimeZone::class.java)
        .apply { isAccessible = true }

    @Volatile private var result: Any? = null

    @Test
    fun benchmarkAndCheckRuleResults() {
        for (count in listOf(1_000, 10_000)) {
            val cutoff = StagedCleanupRules.retentionCutoffMillis(now, timeZone = zone)
            val rows = fixture(count, cutoff)
            val retained = setOf("$primary|1")
            val skipped = setOf("$primary|2")
            val recycled = setOf("$primary|3")
            val keys = declared.map(StagedCleanupRules::normalize).toSet()
            // Mirrors the production filter alone so grouping and selected-source summaries
            // do not inflate this timing. Its output is checked against select() below.
            val filter = {
                rows.filter { image ->
                    val key = StagedCleanupRules.stagedSourceKeyOf(image)
                    if (key == null || StagedCleanupRules.normalize(key) !in keys) {
                        false
                    } else {
                        val identity = cleanupIdentityKey(image)
                        identity !in retained && identity !in skipped && identity !in recycled
                    }
                }
            }
            val select = {
                StagedCleanupRules.select(rows, declared, retained, skipped, recycled, now, zone)
            }
            val available = StagedCleanupRules.availableSources(rows)
            val matched = filter()
            val known = matched.filter { it.dateAdded > 0 }
            val (old, recent) = known.partition { it.dateAdded < cutoff }
            val selection = select()
            val declaredSources = selection.selectedSources
            assertEquals(matched.map(::cleanupIdentityKey).sorted(),
                selection.allCandidateImages.map(::cleanupIdentityKey).sorted())
            assertEquals(recent.size, selection.recentGroups.sumOf { it.images.size })
            assertEquals(old.size, selection.oldGroups.sumOf { it.images.size })
            assertEquals(listOf(8L, 6L), selection.oldGroups.flatMap { it.images }
                .filter { it.id in 1L..8L }.map { it.id })
            assertEquals(listOf(7L, 1L), selection.recentGroups.flatMap { it.images }
                .filter { it.id in 1L..8L }.map { it.id })
            assertEquals(listOf(4L), selection.unknownTimeImages.filter { it.id in 1L..8L }.map { it.id })
            assertEquals(empty.relativePath, "Pictures/${declaredSources.last().displayName}/")
            assertEquals(0, declaredSources.last().imageCount)
            assertEquals(listOf("Screenshots", "Screenshots"), available.filter {
                it.key.relativePath == "dcim/screenshots"
            }.map { it.displayName })
            val stages = linkedMapOf<String, () -> Any?>(
                "availableSources" to { StagedCleanupRules.availableSources(rows) },
                "filterOnly" to filter,
                "groupByDay" to { groupByDay.invoke(StagedCleanupRules, old, zone) to
                    groupByDay.invoke(StagedCleanupRules, recent, zone) },
                "selectTotal" to select
            )
            repeat(14) { stages.values.forEach { result = it() } }
            val samples = stages.mapValues { mutableListOf<Long>() }
            repeat(25) {
                stages.forEach { (name, action) ->
                    val start = System.nanoTime()
                    result = action()
                    samples.getValue(name).add(System.nanoTime() - start)
                }
            }
            val snapshot = listOf(
                available.joinToString("\n"),
                declaredSources.joinToString("\n"),
                groups(selection.oldGroups),
                groups(selection.recentGroups),
                selection.unknownTimeImages.joinToString(",", transform = ::cleanupIdentityKey)
            ).joinToString("\n---\n")
            val sha = MessageDigest.getInstance("SHA-256").digest(snapshot.encodeToByteArray())
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
            println("[staged-rules-perf] rows=$count matched=${matched.size} fingerprint=$sha")
            samples.forEach { (name, values) ->
                val sorted = values.sorted()
                println("[staged-rules-perf] rows=$count stage=$name medianNanos=${sorted[12]} p90Nanos=${sorted[22]} samplesNanos=${values.joinToString(",")}")
            }
        }
    }

    private fun groups(groups: List<StagedCleanupDayGroup>) =
        groups.joinToString("\n") { group ->
            "${group.dayStartMillis}:${group.images.joinToString(",", transform = ::cleanupIdentityKey)}"
        }

    private fun fixture(count: Int, cutoff: Long): List<ImageFile> {
        val random = Random(105)
        val day = 86_400_000L
        val boundary = listOf(
            photo(1, primary, screenshots.relativePath, cutoff - 500),
            photo(1, secondary, secondScreenshots.relativePath, cutoff),
            photo(2, primary, "dcim/screenshots/", cutoff - 500),
            photo(3, primary, "dcim/screenshots/", cutoff - 500),
            photo(4, primary, "dcim/screenshots/", 0),
            photo(5, primary, " ", cutoff - 500),
            photo(6, primary, "dcim/screenshots/", cutoff - 1),
            photo(7, primary, "dcim/screenshots/", cutoff + 1),
            photo(8, secondary, secondScreenshots.relativePath, cutoff - 1)
        )
        return boundary + List(count - boundary.size) { index ->
            val volume = if (random.nextInt(4) == 0) secondary else primary
            val path = when (random.nextInt(8)) {
                0, 1 -> "dcim/screenshots/"
                2 -> "Pictures/Screenshots/"
                3 -> "Download/"
                4 -> "DCIM/Camera/"
                5, 6 -> "Pictures/Album-${random.nextInt(42)}/"
                else -> null
            }
            val date = if (random.nextInt(25) == 0) 0L else now - random.nextLong(35 * day)
            photo(index + 100L, volume, path, date)
        }
    }

    private fun photo(id: Long, volume: String, path: String?, added: Long) = ImageFile(
        id = id,
        uri = Uri.EMPTY,
        displayName = "synthetic-$id.png",
        dateModified = added,
        size = 1024,
        width = 720,
        height = 1280,
        bucketDisplayName = null,
        volumeName = volume,
        relativePath = path,
        dateAdded = added
    )
}
