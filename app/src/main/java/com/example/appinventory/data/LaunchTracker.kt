package com.example.appinventory.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** What the app's own database has proven about one package. */
data class TrackedLaunches(val count: Long, val lastEventMs: Long)

/**
 * Pure accumulation rule, unit-testable on the JVM.
 *
 * Two honesty rules:
 *
 * 1. Cross-scan dedup: the OS event log overlaps between scans, so windows
 *    must NOT be summed — only events strictly newer than the stored
 *    high-water mark count. If the device clock jumps backwards, older
 *    observed timestamps are ignored (never double-counts, never fabricates).
 *
 * 2. Per-launch dedup: one user launch often logs SEVERAL ACTIVITY_RESUMED
 *    events (splash → main activity, Play-Integrity license check, …). The
 *    OS's own appLaunchCount counts task launches, but UsageEvents exposes
 *    no task info, so we approximate: resumes within [SESSION_GAP_MS] of each
 *    other belong to one launch session and count once. Trade-off:
 *    two deliberate launches < 60s apart merge into one (under-counts the
 *    rare case) instead of every multi-activity launch inflating the count
 *    (which would over-count the common case).
 */
object LaunchAccumulator {
    const val SESSION_GAP_MS = 60_000L

    fun accumulate(stored: TrackedLaunches?, eventTimes: List<Long>): TrackedLaunches {
        val base = stored ?: TrackedLaunches(0L, 0L)
        val fresh = eventTimes.filter { it > base.lastEventMs }.sorted()
        // Seeding with the stored high-water mark keeps a session that straddles
        // two scans (already counted) from being counted a second time.
        var launches = 0
        var last = base.lastEventMs
        for ((i, ts) in fresh.withIndex()) {
            // With no stored state, base.lastEventMs == 0 is a sentinel, not a
            // real session end — the first event always starts a session.
            val newSession = (stored == null && i == 0) || ts - last > SESSION_GAP_MS
            if (newSession) launches++
            last = ts
        }
        val newest = eventTimes.maxOrNull() ?: base.lastEventMs
        return TrackedLaunches(base.count + launches, maxOf(base.lastEventMs, newest))
    }
}

interface TrackerStore {
    fun loadAll(): Map<String, TrackedLaunches>
    fun saveAll(states: Map<String, TrackedLaunches>)
}

/**
 * Own-DB persistence (SQLite in internal storage) for observed launches.
 * Survives OS usage-stats resets and the ~24h event-log retention; this is
 * the fallback that keeps future-launch counts growing independently.
 */
class AndroidTrackerStore(private val ctx: Context) : TrackerStore {
    private val db: SQLiteDatabase by lazy {
        ctx.openOrCreateDatabase("launch_tracker", Context.MODE_PRIVATE, null).apply {
            execSQL(
                "CREATE TABLE IF NOT EXISTS tracked(" +
                    "pkg TEXT PRIMARY KEY, launches INTEGER NOT NULL, last_event_ms INTEGER NOT NULL)"
            )
        }
    }

    override fun loadAll(): Map<String, TrackedLaunches> =
        db.rawQuery("SELECT pkg, launches, last_event_ms FROM tracked", null).use { c ->
            val m = HashMap<String, TrackedLaunches>()
            while (c.moveToNext()) m[c.getString(0)] = TrackedLaunches(c.getLong(1), c.getLong(2))
            m
        }

    override fun saveAll(states: Map<String, TrackedLaunches>) {
        val db = this.db
        db.beginTransaction()
        try {
            db.compileStatement("INSERT OR REPLACE INTO tracked(pkg, launches, last_event_ms) VALUES (?, ?, ?)")
                .use { st ->
                    for ((pkg, s) in states) {
                        st.clearBindings()
                        st.bindString(1, pkg)
                        st.bindLong(2, s.count)
                        st.bindLong(3, s.lastEventMs)
                        st.execute()
                    }
                }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

/**
 * In-memory accumulation layer over a [TrackerStore]. One instance lives with
 * one [AndroidUsageSource]: loads once, mutates per scan, persists after the
 * scan so observations survive process death.
 */
class LaunchTracker(private val store: TrackerStore) {
    private val states = HashMap<String, TrackedLaunches>()
    private var loaded = false
    private var dirty = false

    fun observe(pkg: String, eventTimes: List<Long>) {
        ensureLoaded()
        if (eventTimes.isEmpty()) return
        val next = LaunchAccumulator.accumulate(states[pkg], eventTimes)
        if (next != states[pkg]) {
            states[pkg] = next
            dirty = true
        }
    }

    /** null => we have never observed this package (no own-DB evidence). */
    fun state(pkg: String): TrackedLaunches? {
        ensureLoaded()
        return states[pkg]
    }

    fun all(): Map<String, TrackedLaunches> {
        ensureLoaded()
        return states
    }

    /** Persists accumulated observations; a no-op when nothing changed. */
    fun save() {
        if (dirty) {
            store.saveAll(states)
            dirty = false
        }
    }

    private fun ensureLoaded() {
        if (!loaded) {
            loaded = true
            states.putAll(store.loadAll())
        }
    }
}