package com.tabula.v3.data.repository

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MediaReadAvailabilityTest {
    @Test fun failedQueryCannotPublishEmptyLibrary() {
        var unavailable = true
        ShadowContentResolver.registerProviderInternal("media", object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun query(
                uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?
            ): Cursor? = if (unavailable) null else MatrixCursor(requireNotNull(projection))
            override fun insert(uri: Uri, values: ContentValues?): Uri = error("Unexpected write")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected write")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
                error("Unexpected write")
        })
        val repo = LocalImageRepository(RuntimeEnvironment.getApplication())
        assertThrows(IOException::class.java) { runBlocking { repo.loadAllData() } }
        unavailable = false
        assertTrue(runBlocking { repo.loadAllData() }.allImages.isEmpty())
    }
}
