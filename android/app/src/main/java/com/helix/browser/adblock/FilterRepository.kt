package com.helix.browser.adblock

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.WorkerThread
import com.helix.browser.BuildConfig
import com.helix.browser.billing.BillingManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Owns the filter lists on disk: the bundled seed lists, the community lists
 * downloaded at runtime, the user's custom lists (Helix Plus) and the compiled
 * binary cache that [AdBlocker] loads at startup.
 */
object FilterRepository {

    enum class Category { ADS, TRACKERS }

    data class FilterList(
        val id: String,
        val title: String,
        val url: String,
        val category: Category,
        val custom: Boolean = false
    )

    class UpdateResult(val updated: Int, val failed: Int)

    /**
     * Community lists fetched at runtime, never redistributed inside the APK.
     * Credits and licences are shown in the Filter lists screen.
     */
    val builtInLists = listOf(
        FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt", Category.ADS),
        FilterList("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt", Category.TRACKERS),
        FilterList("abpvn", "ABPVN (Việt Nam)", "https://raw.githubusercontent.com/abpvn/abpvn/master/filter/abpvn.txt", Category.ADS),
        FilterList(
            "peterlowe", "Peter Lowe's Ad and tracking server list",
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
            Category.ADS
        )
    )

    private const val TAG = "FilterRepository"
    private const val PREFS = "helix_adblock"
    private const val KEY_CUSTOM_LISTS = "custom_lists"
    private const val KEY_LAST_UPDATE = "last_update"
    private const val KEY_COMPILED_FOR = "compiled_for"
    private const val MAX_LIST_BYTES = 25L * 1024 * 1024
    private const val TIMEOUT_MS = 20_000

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun dir(context: Context) = File(context.filesDir, "adblock").apply { mkdirs() }
    private fun listFile(context: Context, list: FilterList) = File(dir(context), "list-${list.id}.txt")
    private fun compiledFile(context: Context) = File(dir(context), "compiled.bin")

    // --- List catalogue ---

    fun customLists(context: Context): List<FilterList> =
        (prefs(context).getStringSet(KEY_CUSTOM_LISTS, emptySet()) ?: emptySet()).sorted().map { url ->
            FilterList("custom-" + java.lang.Long.toHexString(Domains.hash(url)), url, url, Category.ADS, custom = true)
        }

    /** @return false when [url] is not an https URL or is already present. */
    fun addCustomList(context: Context, url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("https://") || clean.length > 2048) return false
        val current = prefs(context).getStringSet(KEY_CUSTOM_LISTS, emptySet()) ?: emptySet()
        if (clean in current || builtInLists.any { it.url == clean }) return false
        prefs(context).edit().putStringSet(KEY_CUSTOM_LISTS, current + clean).apply()
        return true
    }

    fun removeCustomList(context: Context, list: FilterList) {
        val current = prefs(context).getStringSet(KEY_CUSTOM_LISTS, emptySet()) ?: emptySet()
        prefs(context).edit()
            .putStringSet(KEY_CUSTOM_LISTS, current - list.url)
            .remove(etagKey(list)).remove(rulesKey(list))
            .apply()
        listFile(context, list).delete()
    }

    fun lastUpdate(context: Context): Long = prefs(context).getLong(KEY_LAST_UPDATE, 0L)

    /** Rules the engine accepted from [list], or -1 if it was never downloaded. */
    fun ruleCount(context: Context, list: FilterList): Int = prefs(context).getInt(rulesKey(list), -1)

    private fun etagKey(list: FilterList) = "etag_${list.id}"
    private fun rulesKey(list: FilterList) = "rules_${list.id}"

    // Custom lists are a Helix Plus feature: they stay on disk if the
    // subscription lapses but are left out of the compiled set.
    private fun activeLists(context: Context): List<FilterList> {
        val premium = BillingManager.getInstance(context).isPremium.value
        return if (premium) builtInLists + customLists(context) else builtInLists
    }

    private fun cacheTag(context: Context): String {
        val premium = BillingManager.getInstance(context).isPremium.value
        return "${BuildConfig.VERSION_CODE}:$premium"
    }

    // --- Loading / compiling ---

    @WorkerThread
    fun loadInitial(context: Context): AdBlocker.Filters {
        val cache = compiledFile(context)
        if (cache.exists() && prefs(context).getString(KEY_COMPILED_FOR, null) == cacheTag(context)) {
            try {
                DataInputStream(BufferedInputStream(cache.inputStream(), 64 * 1024)).use { input ->
                    return AdBlocker.Filters(FilterSet.readFrom(input), FilterSet.readFrom(input))
                }
            } catch (e: IOException) {
                Log.w(TAG, "Compiled filter cache unreadable, rebuilding", e)
            }
        }
        return recompile(context)
    }

    /** Rebuilds the compiled set from the seed and every downloaded list. */
    @WorkerThread
    @Synchronized
    fun recompile(context: Context): AdBlocker.Filters {
        val ads = FilterSet.Builder()
        val trackers = FilterSet.Builder()
        parseAsset(context, "adblock/seed_ads.txt", ads)
        parseAsset(context, "adblock/seed_trackers.txt", trackers)

        val editor = prefs(context).edit()
        for (list in activeLists(context)) {
            val file = listFile(context, list)
            if (!file.exists()) continue
            try {
                val accepted = file.bufferedReader().useLines { lines ->
                    FilterParser.parse(lines, if (list.category == Category.ADS) ads else trackers)
                }
                editor.putInt(rulesKey(list), accepted)
            } catch (e: IOException) {
                Log.w(TAG, "Could not read ${list.id}", e)
            }
        }

        val filters = AdBlocker.Filters(ads.build(), trackers.build())
        // Write to a temp file and rename so a crash mid-write can never
        // leave a truncated cache behind.
        val cache = compiledFile(context)
        val tmp = File(cache.parentFile, cache.name + ".tmp")
        try {
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 64 * 1024)).use { out ->
                filters.ads.writeTo(out)
                filters.trackers.writeTo(out)
            }
            if (tmp.renameTo(cache)) editor.putString(KEY_COMPILED_FOR, cacheTag(context))
        } catch (e: IOException) {
            Log.w(TAG, "Could not write compiled filter cache", e)
            tmp.delete()
        }
        editor.apply()
        AdBlocker.swap(filters)
        return filters
    }

    private fun parseAsset(context: Context, name: String, into: FilterSet.Builder) {
        try {
            context.assets.open(name).bufferedReader().useLines { FilterParser.parse(it, into) }
        } catch (e: IOException) {
            Log.w(TAG, "Missing seed list $name", e)
        }
    }

    // --- Updating ---

    /**
     * Downloads every active list that changed on the server (ETag) and
     * recompiles. Safe to call repeatedly; a failed list keeps its old copy.
     */
    @WorkerThread
    @Synchronized
    fun update(context: Context): UpdateResult {
        var updated = 0
        var failed = 0
        for (list in activeLists(context)) {
            when (download(context, list)) {
                Fetch.UPDATED -> updated++
                Fetch.FAILED -> failed++
                Fetch.NOT_MODIFIED -> Unit
            }
        }
        if (updated > 0 || !compiledFile(context).exists() ||
            prefs(context).getString(KEY_COMPILED_FOR, null) != cacheTag(context)) {
            recompile(context)
        }
        // Only stamp the time when at least one list answered, so an offline
        // attempt does not postpone the next real update.
        if (failed < activeLists(context).size) {
            prefs(context).edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
        }
        return UpdateResult(updated, failed)
    }

    private enum class Fetch { UPDATED, NOT_MODIFIED, FAILED }

    private fun download(context: Context, list: FilterList): Fetch {
        val target = listFile(context, list)
        val tmp = File(target.parentFile, target.name + ".tmp")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(list.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "HelixBrowser/${BuildConfig.VERSION_NAME} (filter list updater)")
                val etag = prefs(context).getString(etagKey(list), null)
                if (etag != null && target.exists()) setRequestProperty("If-None-Match", etag)
            }
            when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> return Fetch.NOT_MODIFIED
                HttpURLConnection.HTTP_OK -> Unit
                else -> return Fetch.FAILED
            }
            var total = 0L
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_LIST_BYTES) throw IOException("Filter list too large")
                        output.write(buffer, 0, n)
                    }
                }
            }
            // An error page served with 200 would otherwise wipe a good list.
            val usable = tmp.bufferedReader().useLines { lines ->
                FilterParser.parse(lines.take(5000), FilterSet.Builder()) > 0
            }
            if (!usable || !tmp.renameTo(target)) {
                tmp.delete()
                return Fetch.FAILED
            }
            prefs(context).edit().putString(etagKey(list), connection.getHeaderField("ETag")).apply()
            return Fetch.UPDATED
        } catch (e: Exception) {
            Log.w(TAG, "Download failed for ${list.id}: ${e.message}")
            tmp.delete()
            return Fetch.FAILED
        } finally {
            connection?.disconnect()
        }
    }
}
