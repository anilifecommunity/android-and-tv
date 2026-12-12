package com.anilili.ui.sources

import com.anilili.data.reading.ReadingTranslationException
import org.junit.Assert.*
import org.junit.Test

class ReaderTranslationMessageTest {
    @Test fun errorsUseFixedRecoverableTextWithoutEchoingKeysUrlsOrRecognizedContent() {
        val secret = "private-text-and-key https://private.example/page"
        for (error in listOf(IllegalStateException(secret), ReadingTranslationException("provider_unavailable", Exception(secret)),
            ReadingTranslationException(secret))) {
            val message = readingTranslationMessage(error)
            assertFalse(message.contains(secret)); assertFalse(message.contains("https://")); assertTrue(message.contains("retry"))
        }
        assertTrue(readingTranslationMessage(ReadingTranslationException("translation_model_missing")).contains("Nothing was downloaded automatically"))
        assertTrue(readingTranslationMessage(ReadingTranslationException("offline_translation_unavailable")).contains("Choose online explicitly"))
    }
}
