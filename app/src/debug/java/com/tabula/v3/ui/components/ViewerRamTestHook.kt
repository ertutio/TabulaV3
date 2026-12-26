package com.tabula.v3.ui.components

internal object ViewerRamTestHook {
    @Volatile var forceLowRam: Boolean? = null
}
