package com.dkapp.benchmark

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemTelemetryCollectorTest {

    @Test
    fun `parseProcStatFaults handles spaces and parentheses in comm accurately`() {
        // pid (comm with (parens) and spaces) state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt ...
        val statLine = "12345 (com.dkapp (worker 1)) R 100 100 0 0 -1 4194304 987654 120 42 5"
        val (minflt, majflt) = SystemTelemetryCollector.parseProcStatFaults(statLine)
        assertEquals(987654L, minflt)
        assertEquals(42L, majflt)
    }

    @Test
    fun `parseMemInfoAvailableAndSwap extracts MemAvailable and SwapCached in kB`() {
        val lines = sequenceOf(
            "MemTotal:       15423488 kB",
            "MemFree:          412000 kB",
            "MemAvailable:    7245120 kB",
            "SwapCached:       131072 kB",
            "Active:          4012300 kB"
        )
        val (avail, swap) = SystemTelemetryCollector.parseMemInfoAvailableAndSwap(lines)
        assertEquals(7245120L, avail)
        assertEquals(131072L, swap)
    }
}
