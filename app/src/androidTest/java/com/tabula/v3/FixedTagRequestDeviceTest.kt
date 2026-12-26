package com.tabula.v3.ui.components

import android.net.Uri
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import org.junit.Test
import com.tabula.v3.data.repository.mediaIdentityKey

class FixedTagRequestDeviceTest {
    private val image = ImageFile(1, Uri.parse("content://fixture/1"), "x", 0, 1, 1, 1, null)
    private val target = Album(name = "selected")
    private val hidden = Album(name = "hidden", isHidden = true)

    @Test fun matchingNumericIdInAnotherVolumeDoesNotSuppressRestore() {
        val original = image.copy(volumeName = "external_primary")
        val other = image.copy(volumeName = "other")
        check(original.mediaIdentityKey() != other.mediaIdentityKey())
        val secondVolume = other.copy(uri = Uri.parse("content://media/other/images/media/1"))
        check(com.tabula.v3.di.cardMemoryCacheKey(original) != com.tabula.v3.di.cardMemoryCacheKey(secondVolume))
        check(original.mediaIdentityKey() == original.copy(displayName = "changed").mediaIdentityKey())
    }

    @Test fun visibleIndexIsNotAlbumIdentity() {
        val request = FixedTagRequest(image, target, 1)
        val received = mutableListOf<Pair<ImageFile, Album>>()
        repeat(2) {
            dispatchClassification(request, image.copy(id = 2), hidden) { i, a -> received.add(i to a) }
        }
        check(received == listOf(image to target))
    }

    @Test fun cancellationAndCallbackFailureCannotReplay() {
        val canceled = FixedTagRequest(image, target, 1)
        canceled.finish()
        canceled.complete { _, _ -> error("late completion") }
        val failed = FixedTagRequest(image, target, 1)
        check(runCatching { failed.complete { _, _ -> error("injected") } }.isFailure)
        failed.complete { _, _ -> error("replayed failure") }
        var count = 0
        FixedTagRequest(image, target, 1).complete { _, _ -> count++ }
        check(count == 1)
    }
}
