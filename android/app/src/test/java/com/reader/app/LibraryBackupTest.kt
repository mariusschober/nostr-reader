package com.reader.app

import com.reader.app.data.BackupDocument
import com.reader.app.data.BackupDocumentLabel
import com.reader.app.data.BackupLabel
import com.reader.app.data.BackupPayload
import com.reader.app.data.HighlightEntity
import com.reader.app.data.LibraryBackup
import org.junit.Assert.*
import org.junit.Test

class LibraryBackupTest {
  private fun samplePayload(): BackupPayload = BackupPayload(
    version = 1,
    exportedAt = 1_770_000_000_000L,
    documents = listOf(
      BackupDocument(
        documentId = "a".repeat(64),
        title = "Encrypted Backup Test",
        sourceType = "web",
        sourceName = "example.com",
        sourceUrl = "https://example.com/post",
        author = "Ada",
        capturedAt = 1_770_000_000_000L,
        canonicalMarkdown = "# Encrypted Backup Test\n\nBody paragraph.\n",
        wordCount = 5,
        list = "priority",
        createdAt = 1_770_000_000_000L,
        updatedAt = 1_770_000_000_000L,
        finishedAt = 1_770_000_100_000L,
      ),
    ),
    highlights = listOf(
      HighlightEntity(
        id = "h1",
        documentId = "a".repeat(64),
        quote = "Body paragraph.",
        sourceTitle = "Encrypted Backup Test",
        sourceUrl = "https://example.com/post",
        createdAt = 1_770_000_000_000L,
        updatedAt = 1_770_000_000_000L,
        startBlockId = "b1",
        startOffset = 0,
        endBlockId = "b1",
        endOffset = 15,
        projectionVersion = 1,
        canonicalStart = 25,
        canonicalEnd = 40,
        prefixContext = "",
        suffixContext = "",
        color = "GREEN",
        important = true,
      ),
    ),
    labels = listOf(
      BackupLabel("lbl-1", "Deep Reading", "deep reading", 1_770_000_000_000L, 1_770_000_000_000L),
    ),
    documentLabels = listOf(
      BackupDocumentLabel("a".repeat(64), "lbl-1", 1_770_000_000_000L),
    ),
  )

  @Test fun encryptedBackupRoundTripsDocumentsHighlightsAndLabels() {
    val payload = samplePayload()
    val blob = LibraryBackup.encryptPayload(payload, "correct horse battery staple".toCharArray())
    val restored = LibraryBackup.decryptPayload(blob, "correct horse battery staple".toCharArray())
    assertEquals(payload, restored)
  }

  @Test fun wrongPassphraseAndTamperedCiphertextFailClosed() {
    val blob = LibraryBackup.encryptPayload(samplePayload(), "correct horse battery staple".toCharArray())
    try {
      LibraryBackup.decryptPayload(blob, "wrong passphrase here".toCharArray())
      fail("wrong passphrase must fail")
    } catch (_: IllegalArgumentException) {}

    val tampered = blob.copyOf()
    tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
    try {
      LibraryBackup.decryptPayload(tampered, "correct horse battery staple".toCharArray())
      fail("tampered backup must fail")
    } catch (_: IllegalArgumentException) {}
  }

  @Test fun shortPassphraseIsRejected() {
    try {
      LibraryBackup.encryptPayload(samplePayload(), "short".toCharArray())
      fail("short passphrase must be rejected")
    } catch (_: IllegalArgumentException) {}
  }
}
