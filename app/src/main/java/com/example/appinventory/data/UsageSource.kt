package com.example.appinventory.data

import android.app.usage.UsageEvents
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method

interface UsageSource {
    fun launchCount(pkg: String, since: Long): Long
    fun lastLaunch(pkg: String, since: Long): Long
}

// Hybrid of the two usage-history sources Android exposes, honest about what
// each can prove:
//
// 1. queryEvents() — the raw event log. Precise, but the OS prunes it
//    aggressively (days at most), so older launches vanish from it.
// 2. queryUsageStats(INTERVAL_YEARLY, ...) — the aggregated stats DB. It
//    retains lastTimeUsed for months, proving an app WAS used even after its
//    events have been pruned.
//
// The stats DB also carries a true per-app launch counter — AOSP's
// mAppLaunchCount, "launched as an activity from outside the app, excluding
// intra-app transitions" — but it is @hide, not public SDK. Current AOSP
// (verified on main and android16-release) serializes it through the Parcel,
// so we probe it once via reflection; if the device's hidden-API enforcement
// allows it, counts become real historical numbers instead of fabricated 0s.
//
// Merged per package:
//   lastLaunch  = max(event timeStamp, stats lastTimeUsed), sentinel-filtered
//   launchCount = max(event count, hidden stats count) when either proves use;
//                 -1 when stats prove use but no count survived (blank in UI);
//                 0 only when neither source has any trace (=> NEVER badge).
//
// Builds both maps in ONE pass each (lazily, once), then answers per-package
// in O(1). Querying per package (300 Binder calls) made the first scan >20s.
//
// Access handling: without Usage Access both queries return nothing, so we
// report -1 (unknown/blank) instead of fabricating a 0. The cache is
// invalidated whenever the grant state changes.
class AndroidUsageSource(private val ctx: Context) : UsageSource {
    private val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    // null => not yet cached; guarded by main-thread usage.
    private var cachedGranted: Boolean? = null
    private var cache: Map<String, Pair<Long, Long>>? = null // pkg -> (launchCount, lastResumeMs)
    // True when the queries failed outright (no service, SecurityException…):
    // everything must then report "unknown" (-1), never a fabricated 0.
    private var cacheUnknown = false

    private fun granted(): Boolean = UsageAccess.hasUsageAccess(ctx)

    private fun ensure(): Map<String, Pair<Long, Long>> {
        val g = granted()
        if (cachedGranted != g) {
            cachedGranted = g
            cache = null
            cacheUnknown = false
        }
        if (cache != null) return cache!!
        val m = HashMap<String, Pair<Long, Long>>()
        if (g) {
            val manager = usm
            if (manager == null) {
                cacheUnknown = true
            } else try {
                    val now = System.currentTimeMillis()
                    val from = now - WINDOW_MS

                    // 1) Raw event log: precise for the recent window, heavily pruned.
                    val evCount = HashMap<String, Long>()
                    val evLast = HashMap<String, Long>()
                    val ev = manager.queryEvents(from, now)
                    val e = UsageEvents.Event()
                    while (ev.hasNextEvent()) {
                        ev.getNextEvent(e)
                        if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                            evCount[e.packageName] = (evCount[e.packageName] ?: 0L) + 1L
                            if (e.timeStamp > (evLast[e.packageName] ?: 0L)) {
                                evLast[e.packageName] = e.timeStamp
                            }
                        }
                    }

                    // 2) Aggregated stats DB: long retention; merge with max().
                    val stats = queryStats(manager, from, now)
                    val pkgs = HashSet<String>(evCount.size + stats.size)
                    pkgs.addAll(evCount.keys)
                    pkgs.addAll(stats.keys)
                    for (pkg in pkgs) {
                        val ec = evCount[pkg] ?: 0L
                        val el = evLast[pkg] ?: 0L
                        val st = stats[pkg] // (hiddenCount, lastMs)
                        val sc = (st?.first ?: 0).toLong()
                        val sl = st?.second ?: 0L
                        val last = maxOf(el, sl)
                        val count = maxOf(ec, sc)
                        m[pkg] = when {
                            count > 0 -> count to last
                            last > 0 -> -1L to last // used (stats prove it), count unavailable
                            else -> 0L to last      // no trace anywhere => never opened
                        }
                    }
            } catch (t: Throwable) {
                Log.w(TAG, "usage query failed", t)
                cacheUnknown = true
            }
            cache = m
        } // denied: cache stays empty; launchCount/lastLaunch report unknown
        return cache ?: emptyMap()
    }

    // One pass over the stats DB. Buckets are disjoint in time, so hidden
    // launch counts sum across entries while lastTimeUsed takes the max.
    // Never-used apps carry a 1970/epoch sentinel in lastTimeUsed; filter it.
    private fun queryStats(
        manager: UsageStatsManager,
        from: Long,
        now: Long,
    ): Map<String, Pair<Int, Long>> {
        val buckets: List<UsageStats> =
            manager.queryUsageStats(UsageStatsManager.INTERVAL_YEARLY, from, now)
        val m = HashMap<String, Pair<Int, Long>>()
        for (s in buckets) {
            val pkg = s.packageName ?: continue
            val last = if (s.lastTimeUsed >= MIN_VALID_MS) s.lastTimeUsed else 0L
            val hidden = hiddenLaunchCount(s) ?: 0
            val old = m[pkg]
            m[pkg] = ((old?.first ?: 0) + hidden) to maxOf(old?.second ?: 0L, last)
        }
        Log.i(TAG, "stats buckets=${buckets.size}, hidden launch count available=${hiddenLaunchCount(buckets.firstOrNull()) != null}")
        return m
    }

    // Hidden-API probe for AOSP's mAppLaunchCount. The getter is @SystemApi and
    // the field is @hide, but both are written through the Parcel on current
    // AOSP branches. Returns null when this device's hidden-API enforcement
    // blocks reflection (typical for targetSdk >= 28) — then the count is
    // simply never shown, and "used but count unknown" renders as -1/blank.
    private var hiddenProbeDone = false
    private var hiddenMethod: Method? = null
    private var hiddenField: Field? = null

    private fun hiddenLaunchCount(s: UsageStats?): Int? {
        if (s == null) return null
        if (!hiddenProbeDone) {
            hiddenProbeDone = true
            try {
                hiddenMethod = UsageStats::class.java.getMethod("getAppLaunchCount")
            } catch (_: Throwable) {
                hiddenMethod = null
            }
            if (hiddenMethod == null) {
                try {
                    val f = UsageStats::class.java.getDeclaredField("mAppLaunchCount")
                    f.isAccessible = true
                    hiddenField = f
                } catch (_: Throwable) {
                    hiddenField = null
                }
            }
        }
        return try {
            val meth = hiddenMethod
            val fld = hiddenField
            when {
                meth != null -> meth.invoke(s) as? Int
                fld != null -> fld.getInt(s)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun launchCount(pkg: String, since: Long): Long {
        if (!granted()) return -1L // unknown/no data, not a fabricated 0
        ensure()
        if (cacheUnknown) return -1L // queries failed => unknown, never 0
        return cache?.get(pkg)?.first ?: 0L // granted + no trace anywhere => never opened
    }

    override fun lastLaunch(pkg: String, since: Long): Long {
        if (!granted()) return -1L
        ensure()
        if (cacheUnknown) return -1L
        val v = cache?.get(pkg)?.second ?: -1L
        return if (v > 0) v else -1L // 0 = no usage evidence => unknown/blank
    }

    private companion object {
        const val TAG = "AppInventoryUsage"
        const val WINDOW_MS = 5L * 365L * 24L * 60L * 60L * 1000L
        // 2001-01-01 UTC: anything older is an unset/sentinel timestamp.
        const val MIN_VALID_MS = 978307200000L
    }
}
