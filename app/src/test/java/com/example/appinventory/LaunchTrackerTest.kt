package com.example.appinventory

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import com.example.appinventory.data.LaunchAccumulator
import com.example.appinventory.data.LaunchTracker
import com.example.appinventory.data.TrackerStore
import com.example.appinventory.data.TrackedLaunches

class FakeTrackerStore : TrackerStore {
    val states = HashMap<String, TrackedLaunches>()
    var saves = 0
    override fun loadAll(): Map<String, TrackedLaunches> = states.toMap()
    override fun saveAll(s: Map<String, TrackedLaunches>) {
        saves++
        states.putAll(s)
    }
}

class LaunchTrackerTest {
    // Timestamps are epoch-ms, spaced > SESSION_GAP_MS apart unless testing sessions.

    @Test fun countsEachDistantEventAsOneLaunch() {
        val g = LaunchAccumulator.SESSION_GAP_MS
        // Two launches spaced well beyond the gap.
        assertEquals(
            TrackedLaunches(2, 4 * g),
            LaunchAccumulator.accumulate(null, listOf(2 * g, 4 * g))
        )
    }

    @Test fun multiActivityLaunchCountsOnce() {
        // One launch logs splash + main + license-check resumes seconds apart.
        val r = LaunchAccumulator.accumulate(null, listOf(1_000_000L, 1_003_000L, 1_005_000L))
        assertEquals(TrackedLaunches(1, 1_005_000L), r)
    }

    @Test fun overlappingWindowsNeverDoubleCount() {
        // Second scan re-reads the same retained log plus one new launch.
        val t = LaunchAccumulator.SESSION_GAP_MS
        val next = LaunchAccumulator.accumulate(TrackedLaunches(2, 2 * t), listOf(t, 2 * t, 4 * t))
        assertEquals(TrackedLaunches(3, 4 * t), next)
    }

    @Test fun sessionContinuedAcrossScansIsNotRecounted() {
        // High-water mark sits inside a session; the next resume of the same
        // session (< gap away) must not add another launch.
        val r = LaunchAccumulator.accumulate(TrackedLaunches(1, 100_000L), listOf(130_000L))
        assertEquals(TrackedLaunches(1, 130_000L), r)
    }

    @Test fun olderTimestampsIgnoredWhenClockSkipsBack() {
        val r = LaunchAccumulator.accumulate(TrackedLaunches(1, 1_000_000L), listOf(500_000L))
        assertEquals(TrackedLaunches(1, 1_000_000L), r)
    }

    @Test fun emptyObservationKeepsStoredState() {
        assertEquals(TrackedLaunches(3, 300_000L), LaunchAccumulator.accumulate(TrackedLaunches(3, 300_000L), emptyList()))
    }

    @Test fun trackerAccumulatesAcrossScansWithoutDoubleCounting() {
        val tr = LaunchTracker(FakeTrackerStore())
        tr.observe("com.a", listOf(100_000L, 400_000L)) // two launches, > gap apart
        tr.observe("com.a", listOf(100_000L, 400_000L, 900_000L)) // same window still in the OS log + one new launch
        assertEquals(TrackedLaunches(3, 900_000L), tr.state("com.a"))
    }

    @Test fun unknownPackageHasNoState() {
        assertNull(LaunchTracker(FakeTrackerStore()).state("com.z"))
    }

    @Test fun savePersistsAndReloads() {
        val store = FakeTrackerStore()
        LaunchTracker(store).apply { observe("com.a", listOf(500_000L)); save() }
        assertEquals(1, store.saves)
        assertEquals(TrackedLaunches(1, 500_000L), LaunchTracker(store).state("com.a"))
    }

    @Test fun saveIsNoOpWhenNothingChanged() {
        val store = FakeTrackerStore()
        val t = LaunchTracker(store)
        t.save()
        t.observe("com.a", emptyList())
        t.save()
        assertEquals(0, store.saves)
    }
}