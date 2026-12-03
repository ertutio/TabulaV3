package com.tabula.v3.data.intent

/** Raw OCR is kept only in RAM for the current media access session. */
class IntentOcrMemory {
    private val entries = android.util.LruCache<String, OcrResult>(1200)

    fun read(engine: String, fingerprint: String): OcrResult? =
        entries.get("$engine:$fingerprint")

    fun write(engine: String, fingerprint: String, result: OcrResult) {
        if (result is OcrResult.Success || result == OcrResult.Empty) {
            entries.put("$engine:$fingerprint", result)
        }
    }

    fun clear() = entries.evictAll()
}
