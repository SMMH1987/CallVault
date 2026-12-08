package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SecretaryJournalTest {

    @Test
    fun keepsOnlySecretaryTagsAndRotatesAtTheCap() {
        val dir = Files.createTempDirectory("secj").toFile()
        val f = File(dir, "secretary-journal.log")
        SecretaryJournal.open(f)
        assertNull(SecretaryJournal.readForReport())

        SecretaryJournal.record("CV:HubUpload", "not a secretary line")
        assertNull(SecretaryJournal.readForReport())

        SecretaryJournal.record("CV:SecAuto", "ringing, answer in 15000 ms")
        assertTrue(SecretaryJournal.readForReport()!!.contains("answer in 15000 ms"))
        assertTrue(SecretaryJournal.wants("CV:SecTiming") && SecretaryJournal.wants("CV:StaffAlarm"))
        assertFalse(SecretaryJournal.wants("CV:RecorderServer"))

        val line = "x".repeat(1023)
        repeat((SecretaryJournal.MAX_BYTES / 1024).toInt() + 5) { SecretaryJournal.record("CV:SecTiming", line) }
        assertTrue(File(dir, "secretary-journal.log.1").exists())
        assertTrue(f.length() < SecretaryJournal.MAX_BYTES)

        SecretaryJournal.clear()
        assertNull(SecretaryJournal.readForReport())
        assertEquals(false, File(dir, "secretary-journal.log.1").exists())
        dir.deleteRecursively()
    }
}
