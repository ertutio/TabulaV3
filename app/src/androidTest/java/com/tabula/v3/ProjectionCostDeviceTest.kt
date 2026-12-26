package com.tabula.v3

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.LocalImageRepository.LoadResult
import com.tabula.v3.data.repository.LocalImageRepository.SystemBucket
import com.tabula.v3.data.repository.projectSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Measures pure projection using the seeded emulator corpus and in-memory recycle rows. */
@RunWith(AndroidJUnit4::class)
class ProjectionCostDeviceTest {
    @Test
    fun projectCorpus() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit corpus opt-in required", args.containsKey("corpusAllow"))
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        check(args.getString("corpusAllow") == "emulator-synthetic")
        check(args.getString("corpusPackage") == context.packageName)
        check(ins.context.packageName == "${context.packageName}.test")
        check(Build.VERSION.SDK_INT >= 33)
        check(context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val run = requireNotNull(args.getString("corpusRun"))
        val count = requireNotNull(args.getString("corpusCount")).toInt()
        require(count == 5200)
        val photos = CorpusFixture(context, run).photos(count)
        val snapshot = runBlocking { LocalImageRepository(context).loadAllData() }
        val sourceByUri = snapshot.allImages.associateBy { it.uri }
        check(sourceByUri.size == count && sourceByUri.keys == photos.toSet())
        check(snapshot.systemBuckets.size == 128)
        check(snapshot.imagesExcludingTabula == snapshot.allImages)
        check(snapshot.allImages.none { it.volumeName.isNullOrEmpty() })

        Log.i(TAG, "kind,package,pid,run,imageCount,bucketCount,softDeleteCount,iteration,elapsedNs,visibleCount")
        val key = "${context.packageName},${Process.myPid()},$run,$count,${snapshot.systemBuckets.size}"
        for (removedCount in listOf(0, 30, 250, 1000)) {
            // Use corpus slot order and evenly spread selected rows across the corpus.
            val selected = List(removedCount) { photos[it * count / removedCount] }
            val removed = selected.map { sourceByUri.getValue(it).copy(deletedAt = 1L) }
            val expected = corpusExpectation(snapshot, selected.toSet())
            repeat(2) { check(projectSnapshot(snapshot, removed) == expected) }
            repeat(5) { iteration ->
                val start = SystemClock.elapsedRealtimeNanos()
                val projected = projectSnapshot(snapshot, removed)
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                check(projected == expected) { "Projection mismatch at softDeleteCount=$removedCount" }
                Log.i(TAG, "PROJECTION,$key,$removedCount,${iteration + 1},$elapsed,${projected.allImages.size}")
            }
        }
    }

    private fun corpusExpectation(snapshot: LoadResult, selected: Set<Uri>): LoadResult {
        val visible = snapshot.allImages.filter { it.uri !in selected }
        val byBucket = visible.groupBy { it.volumeName to requireNotNull(it.relativePath).trimEnd('/') }
        val expectedBuckets = snapshot.systemBuckets.map { bucket ->
            val residents = byBucket[bucket.volumeName to bucket.relativePath].orEmpty()
            bucket.copy(imageCount = residents.size, coverImageId = residents.firstOrNull()?.id)
        }.sortedWith(compareByDescending { it.imageCount })
        check(visible.size == snapshot.allImages.size - selected.size)
        return LoadResult(visible, visible, expectedBuckets)
    }

    @Test
    fun crossVolumeAndLegacyIdentity() {
        val primary = "external_primary"
        val secondary = "ABCD-1234"
        val cameraPath = "DCIM/Camera"
        val aliasPath = "Pictures/Camera"
        val managedPath = "Pictures/Tabula/Camera"
        fun image(id: Long, volume: String?, path: String) = ImageFile(
            id, Uri.parse("content://media/${volume ?: "external"}/images/media/$id"),
            "fixture-$id.jpg", 0L, 1L, 1, 1, "Camera", volumeName = volume, relativePath = "$path/"
        )

        val first = image(1L, primary, cameraPath)
        val next = image(2L, primary, cameraPath)
        val otherVolume = image(1L, secondary, cameraPath)
        val alias = image(3L, primary, aliasPath)
        val managed = image(4L, primary, managedPath)
        val legacyLibraryRow = image(5L, null, cameraPath)
        val buckets = listOf(
            SystemBucket("Camera", 2, 1L, cameraPath, primary),
            SystemBucket("Camera", 1, 1L, cameraPath, secondary),
            SystemBucket("Camera", 1, 3L, aliasPath, primary),
            SystemBucket("Camera", 1, 4L, managedPath, primary),
            SystemBucket("Camera", 1, 5L, cameraPath, null)
        )
        val snapshot = LoadResult(
            listOf(first, otherVolume, next, alias, managed, legacyLibraryRow),
            listOf(first, otherVolume, next, alias, legacyLibraryRow),
            buckets
        )
        check(projectSnapshot(snapshot, emptyList()) == snapshot)

        // The stored URI can be an aggregate alias. Known volume and ID identify the row.
        val storedPrimary = first.copy(uri = Uri.parse("content://media/external/images/media/1"))
        val exact = projectSnapshot(snapshot, listOf(storedPrimary))
        check(exact.allImages == listOf(otherVolume, next, alias, managed, legacyLibraryRow))
        check(exact.imagesExcludingTabula == listOf(otherVolume, next, alias, legacyLibraryRow))
        check(exact.systemBuckets == listOf(buckets[0].copy(imageCount = 1, coverImageId = 2L)) + buckets.drop(1))

        val legacy = projectSnapshot(snapshot, listOf(storedPrimary.copy(volumeName = null), legacyLibraryRow.copy(volumeName = primary)))
        check(legacy.allImages == listOf(next, alias, managed))
        check(legacy.imagesExcludingTabula == listOf(next, alias))
        check(legacy.systemBuckets == listOf(
            buckets[0].copy(imageCount = 1, coverImageId = 2L),
            buckets[2], buckets[3],
            buckets[1].copy(imageCount = 0, coverImageId = null),
            buckets[4].copy(imageCount = 0, coverImageId = null)
        ))
    }

    private companion object {
        const val TAG = "ProjectionCost"
    }
}
