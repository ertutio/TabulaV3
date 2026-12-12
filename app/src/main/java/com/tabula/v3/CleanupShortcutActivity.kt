package com.tabula.v3

import android.app.Activity
import android.content.Intent
import android.os.Bundle

internal enum class CleanupShortcut(val action: String) {
    STAGED("com.tabula.v3.action.STAGED_CLEANUP"),
    RELAY("com.tabula.v3.action.SHARE_PENDING");

    companion object {
        fun from(action: String?): CleanupShortcut? = entries.firstOrNull { it.action == action }
    }
}

/**
 * Android launches manifest shortcuts with CLEAR_TASK. Keep that flag away from the
 * running photo session. Only a known destination is forwarded, never data or grants.
 */
class CleanupShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val destination = CleanupShortcut.from(intent.action)
        if (destination != null && savedInstanceState == null) {
            startActivity(
                Intent(this, MainActivity::class.java).setAction(destination.action)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        finish()
    }
}
