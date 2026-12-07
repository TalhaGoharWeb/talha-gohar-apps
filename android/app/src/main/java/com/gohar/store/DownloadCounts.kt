package com.gohar.store

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Per-app download counter (v1.4.7): the store's own Cloudflare
 * Pages Function + R2 JSON — no Supabase, no new dependency.
 * Framework + org.json + HttpURLConnection only, same pattern as
 * SelfUpdate.check.
 *
 * Endpoint: https://talhagoharapps.pages.dev/api/downloads
 *   GET  -> {"counts": {"<app-id>": <n>, ...}}
 *   POST {"appId": "<id>"} -> {"appId": "<id>", "count": <n>}
 * What counts: one COMPLETED APK download from this app. Not a tap,
 * not an install, not an update check. The store's own self-update
 * id is never recorded.
 *
 * Best-effort by design: the counter NEVER blocks, delays, or fails
 * a download or an install. A failed fetch just hides the chip
 * (unknown, never a misleading 0); a failed POST is silent.
 */
object DownloadCounts {

    private const val COUNTS_URL =
        "https://talhagoharapps.pages.dev/api/downloads"

    private val mainHandler = Handler(Looper.getMainLooper())

    /** In-memory cache, null until the first successful fetch. Null
     * means "unknown" — the chip stays hidden rather than showing a
     * misleading 0 when offline. */
    @Volatile
    private var cache: Map<String, Long>? = null

    @Volatile
    private var fetching = false

    /** Callbacks waiting on the in-flight fetch (dedupe: one
     * network call serves every waiter). Guarded by the object lock. */
    private val waiters = mutableListOf<(Map<String, Long>?) -> Unit>()

    /** Cached count for one app. Null means only "unknown" (never
     * fetched or the fetch failed); a missing key in a PRESENT cache
     * means 0 — the endpoint only lists apps with at least one
     * completed download, so every other app genuinely has 0.
     * Pure read — safe from the 1.5 s poll. */
    fun getCount(appId: String): Long? = cache?.let { it[appId] ?: 0L }

    /**
     * Fetch all counts on a background thread; the callback always
     * runs on the main thread with the map, or null on any failure.
     * Concurrent calls share one network request. A cached map
     * answers immediately with no network.
     */
    @Synchronized
    fun fetchCounts(onResult: ((Map<String, Long>?) -> Unit)? = null) {
        val cached = cache
        if (cached != null) {
            onResult?.let { cb -> mainHandler.post { cb(cached) } }
            return
        }
        if (onResult != null) waiters.add(onResult)
        if (fetching) return
        fetching = true
        Thread {
            val result = fetchNow()
            if (result != null) cache = result
            val done = synchronized(this) {
                fetching = false
                waiters.toList().also { waiters.clear() }
            }
            mainHandler.post { done.forEach { it(result) } }
        }.start()
    }

    private fun fetchNow(): Map<String, Long>? {
        return try {
            val conn = URL(COUNTS_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Accept", "application/json")
            val map = if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                val text = BufferedReader(InputStreamReader(conn.inputStream))
                    .use { it.readText() }
                parse(text)
            } else {
                null
            }
            conn.disconnect()
            map
        } catch (_: Exception) {
            null
        }
    }

    private fun parse(jsonText: String): Map<String, Long>? {
        return try {
            val counts = JSONObject(jsonText).optJSONObject("counts")
                ?: return emptyMap()
            val map = mutableMapOf<String, Long>()
            val keys = counts.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                map[key] = counts.optLong(key, 0)
            }
            map
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Record one completed download, exactly once per (app, version).
     * The ONLY recording path since v1.5.2: AppDownloader
     * .finalizeCompletion() (receiver, foreground and background
     * alike) calls this, never recordDownload() directly. The flag
     * lives in the "downloads" prefs next to the download state and
     * is committed — durable — BEFORE the POST fires, so a second
     * delivery of the same completion broadcast, or a state
     * reconciliation that also observes COMPLETE, can never count
     * the same download twice. A retry of the same version (fresh
     * download after a failed validation) shares the flag, so it
     * still counts once; a NEW versionCode gets a new flag and
     * counts again, as it should.
     */
    @Synchronized
    fun recordDownloadOnce(context: Context, appId: String, versionCode: Long) {
        if (appId == SelfUpdate.STORE_ID) return
        if (versionCode <= 0) {
            // No version to key the flag on: fall back to the plain
            // record (best-effort, as before) rather than dropping
            // the count entirely.
            recordDownload(appId)
            return
        }
        val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        val key = "counted_${appId}_$versionCode"
        if (prefs.getBoolean(key, false)) return
        prefs.edit().putBoolean(key, true).commit()
        recordDownload(appId)
    }

    /**
     * Record one completed download: fire-and-forget POST on a
     * background thread, silent on failure. The cached count is
     * bumped immediately (+1, optimistic) so the user sees their own
     * download counted without waiting for a refetch. Never called
     * for the store's own self-update id.
     */
    fun recordDownload(appId: String) {
        if (appId == SelfUpdate.STORE_ID) return
        bumpCache(appId)
        Thread {
            try {
                val conn = URL(COUNTS_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                val body = JSONObject().put("appId", appId).toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                // Drain the response so the request actually finishes.
                conn.inputStream.use { it.readBytes() }
                conn.disconnect()
            } catch (_: Exception) {
                // Best-effort: a failed record never surfaces.
            }
        }.start()
    }

    @Synchronized
    private fun bumpCache(appId: String) {
        val current = cache ?: return
        val updated = current.toMutableMap()
        updated[appId] = (updated[appId] ?: 0) + 1
        cache = updated
    }
}
