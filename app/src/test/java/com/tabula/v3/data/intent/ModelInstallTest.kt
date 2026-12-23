package com.tabula.v3.data.intent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelInstallTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun recoversPartialModelsAndRejectsDamagedSource() {
        val target = folder.newFile()
        target.writeBytes(ByteArray(1200000))
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(runCatching { installVerifiedModel(target, expected) { "ab".byteInputStream() } }.isFailure)
        assertEquals(1200000L, target.length())
        installVerifiedModel(target, expected) { "abc".byteInputStream() }
        assertEquals("abc", target.readText())
        installVerifiedModel(target, expected) { error("Valid file must be reused") }
    }
}
