package com.baba.callvault.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SecretaryJournalTest {

    private val day = 86_400_000L

    @Test
    fun oneFilePerDayPastDaysCompressedOldDaysDropped() {
        val dir = Files.createTempDirectory("secj").toFile()
        SecretaryJournal.open(dir)
        assertNull(SecretaryJournal.readForReport())
        assertTrue(SecretaryJournal.wants("CV:SecTiming") && SecretaryJournal.wants("CV:StaffAlarm") && SecretaryJournal.wants("CV:PhoneStateReceiver"))
        assertFalse(SecretaryJournal.wants("CV:HubUpload"))

        val now = System.currentTimeMillis()
        SecretaryJournal.write("forty days ago", now - 40 * day)
        SecretaryJournal.write("yesterday: answer in 15000 ms", now - day)
        SecretaryJournal.write("today: session opened", now)

        val names = dir.listFiles()!!.map { it.name }.sorted()
        assertTrue(names.toString(), names.any { it.endsWith(".log.gz") })          // yesterday compressed
        assertTrue(names.toString(), names.any { it == SecretaryJournal.day(now) + ".log" })
        assertFalse(names.toString(), names.any { it.startsWith(SecretaryJournal.day(now - 40 * day)) })

        val report = SecretaryJournal.readForReport()!!
        assertTrue(report.contains("answer in 15000 ms") && report.contains("session opened"))

        SecretaryJournal.clear()
        assertNull(SecretaryJournal.readForReport())
        dir.deleteRecursively()
    }
}
