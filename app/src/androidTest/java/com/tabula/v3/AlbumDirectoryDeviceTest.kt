package com.tabula.v3

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.repository.deleteEmptyAlbumDirectory
import java.nio.file.Files
import org.junit.Test

/** Exercise the link boundary on Android even if the host lacks symlink privileges. */
class AlbumDirectoryDeviceTest {
    @Test fun anEmptyLinkedFolderAndItsTargetAreNeverRemoved() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") &&
            app.packageName in setOf("com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"))
        val scope = Files.createTempDirectory(app.cacheDir.toPath(), "album-link-")
        val root = Files.createDirectory(scope.resolve("root"))
        val sibling = Files.createDirectory(scope.resolve("other"))
        val link = root.resolve("link")
        try {
            Files.createSymbolicLink(link, sibling)
            check(!deleteEmptyAlbumDirectory(root.toFile(), sibling.toFile()))
            check(!deleteEmptyAlbumDirectory(root.toFile(), link.toFile()))
            check(Files.isSymbolicLink(link) && Files.isDirectory(link) && Files.isDirectory(sibling))
            val plain = Files.createDirectory(root.resolve("empty"))
            check(deleteEmptyAlbumDirectory(root.toFile(), plain.toFile()))
            check(!Files.exists(plain))
        } finally {
            Files.deleteIfExists(link)
            Files.deleteIfExists(root)
            Files.deleteIfExists(sibling)
            Files.deleteIfExists(scope)
        }
    }
}
