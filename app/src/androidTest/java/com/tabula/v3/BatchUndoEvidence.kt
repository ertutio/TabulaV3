package com.tabula.v3

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock

/** Screenshots are optional and only written when the test runner requests evidence. */
internal fun captureBatchUndoEvidence(instrumentation: Instrumentation, context: Context, name: String) {
    if (!batchUndoEvidenceRequested()) return

    // The snackbar enters with a slide and fade; capture after the entrance settles.
    SystemClock.sleep(250)
    val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
    try {
        writeBatchUndoEvidence(context, name, bitmap)
    } finally {
        bitmap.recycle()
    }
}

internal fun saveBatchUndoEvidence(context: Context, name: String, bitmap: Bitmap) {
    if (batchUndoEvidenceRequested()) writeBatchUndoEvidence(context, name, bitmap)
}

private fun batchUndoEvidenceRequested(): Boolean =
    androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("captureBatchUndo") == "true"

private fun writeBatchUndoEvidence(context: Context, name: String, bitmap: Bitmap) {
    val directory = requireNotNull(context.getExternalFilesDir(null)).resolve("batch-undo-evidence")
    check(directory.isDirectory || directory.mkdirs())
    directory.resolve("$name.png").outputStream().use { output ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
    }
}

internal fun captureScanAllEvidence(instrumentation: Instrumentation, context: Context, name: String) {
    if (!batchUndoEvidenceRequested()) return

    captureBatchUndoEvidence(instrumentation, context, name)
    val directory = requireNotNull(context.getExternalFilesDir(null)).resolve("batch-undo-evidence")
    val root = requireNotNull(instrumentation.uiAutomation.rootInActiveWindow)
    directory.resolve("$name.xml").outputStream().use { output ->
        val xml = android.util.Xml.newSerializer()
        xml.setOutput(output, "UTF-8")
        xml.startDocument("UTF-8", true)
        xml.startTag(null, "hierarchy")
        fun write(node: android.view.accessibility.AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
            xml.startTag(null, "node")
            xml.attribute(null, "text", node.text?.toString().orEmpty())
            xml.attribute(null, "content-desc", node.contentDescription?.toString().orEmpty())
            xml.attribute(null, "class", node.className?.toString().orEmpty())
            xml.attribute(null, "enabled", node.isEnabled.toString())
            xml.attribute(null, "clickable", node.isClickable.toString())
            xml.attribute(null, "checked", node.isChecked.toString())
            xml.attribute(null, "bounds", bounds.toShortString())
            for (index in 0 until node.childCount) node.getChild(index)?.let(::write)
            xml.endTag(null, "node")
        }
        write(root)
        xml.endTag(null, "hierarchy")
        xml.endDocument()
    }
}
