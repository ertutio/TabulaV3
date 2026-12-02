package com.tabula.v3

import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.permission.MediaPermissionPolicy
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Records what the production gallery query can read without launching an Activity. */
@RunWith(AndroidJUnit4::class)
class GalleryEntryFixturePreflightTest {
    @Test
    fun captureProductionInventory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val level = MediaPermissionPolicy.mediaAccessLevel(Build.VERSION.SDK_INT) { permission ->
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        val report = JSONObject()
            .put("package", context.packageName)
            .put("processUid", Process.myUid())
            .put("appUid", context.applicationInfo.uid)
            .put("permission", level.name)
        val target = context.filesDir.resolve("gallery-entry-fixture-preflight.json")
        try {
            val data = runBlocking { LocalImageRepository(context).loadAllData() }
            val rows = JSONArray(data.allImages.map { photo ->
                JSONObject().put("name", photo.displayName)
                    .put("identity", photo.mediaIdentityKey())
                    .put("relativePath", photo.relativePath)
                    .put("uri", photo.uri.toString())
            })
            report.put("rows", rows)
        } catch (error: Exception) {
            report.put("queryError", error.toString())
            throw error
        } finally {
            target.writeText(report.toString())
        }
    }
}
