package com.supernova.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PackageUpdateTimesTest {
    @Test
    fun scansReuseTheLastSnapshotUntilPackagesChange() {
        var reads = 0
        val times = PackageUpdateTimes {
            reads++
            mapOf("app" to reads.toLong())
        }

        assertEquals(mapOf("app" to 1L), times.snapshot())
        assertEquals(mapOf("app" to 1L), times.snapshot())
        times.invalidate()
        times.invalidate()
        assertEquals(mapOf("app" to 2L), times.snapshot())
        assertEquals(mapOf("app" to 2L), times.snapshot())
        assertEquals(2, reads)
    }

    @Test
    fun packageChangeDuringALoadStaysPendingForTheNextScan() {
        var reads = 0
        lateinit var times: PackageUpdateTimes
        times = PackageUpdateTimes {
            reads++
            if (reads == 1) times.invalidate()
            mapOf("app" to reads.toLong())
        }

        assertEquals(mapOf("app" to 1L), times.snapshot())
        assertEquals(mapOf("app" to 2L), times.snapshot())
        assertEquals(mapOf("app" to 2L), times.snapshot())
    }

    @Test
    fun failedReadKeepsLastKnownTimesUntilTheNextPackageChange() {
        var reads = 0
        val times = PackageUpdateTimes {
            reads++
            check(reads != 2) { "Package manager unavailable" }
            mapOf("app" to reads.toLong())
        }

        assertEquals(mapOf("app" to 1L), times.snapshot())
        times.invalidate()
        assertEquals(mapOf("app" to 1L), times.snapshot())
        assertEquals(mapOf("app" to 1L), times.snapshot())
        times.invalidate()
        assertEquals(mapOf("app" to 3L), times.snapshot())
    }
}
