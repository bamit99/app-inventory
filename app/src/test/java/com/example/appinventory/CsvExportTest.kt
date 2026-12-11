package com.example.appinventory

import org.junit.Test
import kotlin.test.assertEquals
import com.example.appinventory.data.AppEntry
import com.example.appinventory.data.CountSource
import com.example.appinventory.logic.CsvExport

class CsvExportTest {
    @Test fun headerMatchesColumns() {
        assertEquals(listOf("label", "package", "install", "lastLaunch", "launchCount", "countSource", "storageBytes", "cacheBytes"), CsvExport.HEADER)
    }
    @Test fun unknownFieldsExportEmpty() {
        val e = AppEntry("pkg", "Label", 0, 0, -1, -1, -1, -1, true)
        val row = CsvExport.rows(listOf(e)).single()
        assertEquals("", row[3]); assertEquals("", row[4]); assertEquals("unknown", row[5])
        assertEquals("", row[6]); assertEquals("", row[7])
    }
    @Test fun countSourceIsExported() {
        val e = AppEntry("pkg", "L", 0, 0, 7, 5, 0, 0, true, CountSource.TRACKED)
        assertEquals("tracked", CsvExport.rows(listOf(e)).single()[5])
    }
    @Test fun writeHasHeaderPlusRows() {
        val csv = CsvExport.write(listOf(AppEntry("p", "L", 0, 0, 5, 10, 20, 3, true)))
        assertEquals(CsvExport.HEADER.size, csv.lineSequence().first().split(",").size)
        assertEquals(2, csv.trim().lines().size)
    }
}
