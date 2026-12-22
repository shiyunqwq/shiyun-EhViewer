/*
 * Copyright 2026 EhViewer
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.download

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.data.BaseGalleryInfo
import com.hippo.ehviewer.client.data.GalleryDetail
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object DownloadTagStore {
    private const val TAG = "DownloadTagStore"
    private const val CACHE_FILE_NAME = "download_tags_cache.tsv"
    private const val TAG_SEPARATOR = "\u001F"
    private const val BATCH_SIZE = 25
    private const val FLUSH_EVERY_BATCHES = 5
    private const val BATCH_DELAY_MS = 350L

    private const val CHANNEL_ID = "download_tag_sync"
    private const val NOTIFICATION_ID = 41092

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tagMap = ConcurrentHashMap<Long, List<String>>()
    private val translationCache = ConcurrentHashMap<String, String>()
    private val loaded = AtomicBoolean(false)
    private val dirty = AtomicBoolean(false)
    private val fileLock = Any()

    @Volatile
    private var syncJob: Job? = null
    private val syncProcessed = AtomicInteger(0)
    private val syncTotal = AtomicInteger(0)

    private val PREFIX_TO_NAMESPACE = mapOf(
        "a" to "artist",
        "c" to "character",
        "cos" to "cosplayer",
        "f" to "female",
        "g" to "group",
        "l" to "language",
        "loc" to "location",
        "m" to "male",
        "x" to "mixed",
        "o" to "other",
        "p" to "parody",
        "r" to "reclass",
    )

    private fun cacheFile(): File = File(EhApplication.application.filesDir, CACHE_FILE_NAME)

    fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(fileLock) {
            if (loaded.get()) return
            try {
                val file = cacheFile()
                if (file.exists() && file.isFile) {
                    file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (line.isEmpty()) return@forEach
                            val tabIdx = line.indexOf('\t')
                            if (tabIdx <= 0) return@forEach
                            val gid = line.substring(0, tabIdx).toLongOrNull() ?: return@forEach
                            val rawTags = line.substring(tabIdx + 1)
                            val tags = if (rawTags.isEmpty()) {
                                emptyList()
                            } else {
                                rawTags.split(TAG_SEPARATOR).filter { it.isNotEmpty() }
                            }
                            tagMap[gid] = tags
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load download tags cache", t)
            } finally {
                loaded.set(true)
            }
        }
    }

    fun getTags(gid: Long): List<String>? {
        ensureLoaded()
        return tagMap[gid]
    }

    fun getCachedCount(list: List<DownloadInfo>): Int {
        ensureLoaded()
        var count = 0
        for (info in list) {
            if (tagMap.containsKey(info.gid)) {
                count++
            }
        }
        return count
    }

    fun putTags(gid: Long, tags: Array<String>?, flushAsync: Boolean = true) {
        if (gid <= 0L || tags == null) return
        putTags(gid, tags.asList(), flushAsync)
    }

    fun putTags(gid: Long, tags: Collection<String>?, flushAsync: Boolean = true) {
        if (gid <= 0L || tags == null) return
        ensureLoaded()
        val normalized = tags
            .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
            .distinct()
        val existing = tagMap[gid]
        if (existing == normalized && existing != null) return
        tagMap[gid] = normalized
        dirty.set(true)
        if (flushAsync) {
            scope.launch { flushToDisk() }
        }
    }

    fun putFromDetail(detail: GalleryDetail) {
        if (detail.gid <= 0L) return
        val collected = ArrayList<String>()
        detail.tags?.forEach { group ->
            val groupName = group.groupName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            for (rawTag in group) {
                val tag = rawTag.trim()
                if (tag.isEmpty()) continue
                if (groupName.isEmpty() || groupName == "misc") {
                    collected.add(tag)
                } else {
                    collected.add("$groupName:$tag")
                }
            }
        }
        if (collected.isEmpty()) {
            detail.simpleTags?.let { collected.addAll(it) }
        }
        if (collected.isNotEmpty()) {
            putTags(detail.gid, collected, flushAsync = true)
        }
    }

    fun flushToDisk() {
        if (!dirty.getAndSet(false)) return
        synchronized(fileLock) {
            try {
                val target = cacheFile()
                val tmp = File(target.parentFile, "$CACHE_FILE_NAME.tmp")
                BufferedWriter(
                    OutputStreamWriter(FileOutputStream(tmp), StandardCharsets.UTF_8),
                    64 * 1024,
                ).use { writer ->
                    for ((gid, tags) in tagMap) {
                        writer.write(gid.toString())
                        writer.write('\t'.code)
                        if (tags.isNotEmpty()) {
                            writer.write(tags.joinToString(TAG_SEPARATOR))
                        }
                        writer.newLine()
                    }
                }
                if (target.exists()) {
                    target.delete()
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                dirty.set(true)
                Log.w(TAG, "Failed to flush download tags cache", t)
            }
        }
    }

    fun isSyncing(): Boolean = syncJob?.isActive == true

    fun getSyncProgress(): Pair<Int, Int> = syncProcessed.get() to syncTotal.get()

    fun cancelSync(context: Context) {
        syncJob?.cancel()
        syncJob = null
        cancelNotification(context.applicationContext)
    }

    fun startBackgroundSync(
        context: Context,
        allDownloads: List<DownloadInfo>,
        onFinished: ((synced: Int, total: Int) -> Unit)? = null,
    ): Boolean {
        if (isSyncing()) return false
        ensureLoaded()
        val missing = ArrayList<Pair<Long, String>>()
        for (info in allDownloads) {
            val token = info.token
            if (info.gid > 0L && !token.isNullOrEmpty() && !tagMap.containsKey(info.gid)) {
                missing.add(info.gid to token)
            }
        }
        if (missing.isEmpty()) {
            onFinished?.invoke(0, 0)
            return false
        }

        val appContext = context.applicationContext
        syncProcessed.set(0)
        syncTotal.set(missing.size)
        ensureChannel(appContext)
        showProgressNotification(appContext, 0, missing.size)

        syncJob = scope.launch {
            var processed = 0
            var batchCounter = 0
            try {
                var idx = 0
                while (idx < missing.size && isActive) {
                    val end = (idx + BATCH_SIZE).coerceAtMost(missing.size)
                    val batch = ArrayList<BaseGalleryInfo>(end - idx)
                    for (j in idx until end) {
                        val (gid, token) = missing[j]
                        batch.add(
                            BaseGalleryInfo().apply {
                                this.gid = gid
                                this.token = token
                            },
                        )
                    }
                    try {
                        EhEngine.fillGalleryListByApi(batch, EhUrl.referer)
                        for (item in batch) {
                            val tags = item.simpleTags?.mapNotNull {
                                it.trim().takeIf { s -> s.isNotEmpty() }
                            }?.distinct() ?: emptyList()
                            tagMap[item.gid] = tags
                        }
                        dirty.set(true)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Tag sync batch failed at $idx", t)
                    }

                    processed = end
                    syncProcessed.set(processed)
                    batchCounter++
                    if (batchCounter % FLUSH_EVERY_BATCHES == 0) {
                        flushToDisk()
                    }
                    showProgressNotification(appContext, processed, missing.size)
                    idx = end
                    if (idx < missing.size && isActive) {
                        delay(BATCH_DELAY_MS)
                    }
                }
                flushToDisk()
                showDoneNotification(appContext, processed, missing.size)
                onFinished?.invoke(processed, missing.size)
            } catch (ce: CancellationException) {
                flushToDisk()
                cancelNotification(appContext)
                throw ce
            } finally {
                syncJob = null
            }
        }
        return true
    }

    private data class QueryToken(
        val text: String,
        val excluded: Boolean,
        val explicitTagOnly: Boolean,
    )

    fun matchesDownload(info: DownloadInfo, rawQuery: String): Boolean {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return true
        val tokens = parseQueryTokens(trimmed)
        if (tokens.isEmpty()) return true

        val tags = getTags(info.gid) ?: info.simpleTags?.asList()
        for (token in tokens) {
            val matched = matchesSingleToken(info, tags, token)
            if (token.excluded) {
                if (matched) return false
            } else {
                if (!matched) return false
            }
        }
        return true
    }

    private fun parseQueryTokens(rawQuery: String): List<QueryToken> {
        val result = ArrayList<QueryToken>()
        val normalized = rawQuery
            .replace('：', ':')
            .replace('“', '"')
            .replace('”', '"')
        val len = normalized.length
        var i = 0
        while (i < len) {
            while (i < len && normalized[i].isWhitespace()) i++
            if (i >= len) break

            var excluded = false
            if (normalized[i] == '-' && i + 1 < len && !normalized[i + 1].isWhitespace()) {
                excluded = true
                i++
            }

            val sb = StringBuilder()
            var inQuotes = false
            while (i < len) {
                val ch = normalized[i]
                if (ch == '"') {
                    inQuotes = !inQuotes
                    i++
                    continue
                }
                if (!inQuotes && ch.isWhitespace()) {
                    break
                }
                sb.append(ch)
                i++
            }

            var term = sb.toString().trim()
            if (term.endsWith('$')) {
                term = term.dropLast(1).trim()
            }
            if (term.isEmpty()) continue

            var explicitTagOnly = false
            if (term.startsWith("tag:", ignoreCase = true)) {
                term = term.substring(4).trim()
                explicitTagOnly = true
            }
            if (term.isNotEmpty()) {
                result.add(QueryToken(term, excluded, explicitTagOnly))
            }
        }
        return result
    }

    private fun matchesSingleToken(
        info: DownloadInfo,
        tags: List<String>?,
        token: QueryToken,
    ): Boolean {
        val q = token.text
        if (!token.explicitTagOnly) {
            if (info.title?.contains(q, ignoreCase = true) == true) return true
            if (info.titleJpn?.contains(q, ignoreCase = true) == true) return true
            if (info.label?.contains(q, ignoreCase = true) == true) return true
            if (info.uploader?.contains(q, ignoreCase = true) == true) return true
            if (info.simpleLanguage?.contains(q, ignoreCase = true) == true) return true
        }
        if (tags.isNullOrEmpty()) return false
        return matchesTags(tags, q)
    }

    private fun matchesTags(tags: List<String>, rawTerm: String): Boolean {
        val termLower = rawTerm.lowercase(Locale.ROOT)
        val colonIdx = termLower.indexOf(':')
        val queryNs: String?
        val queryBody: String
        if (colonIdx > 0) {
            val rawNs = termLower.substring(0, colonIdx).trim()
            queryNs = PREFIX_TO_NAMESPACE[rawNs] ?: rawNs
            queryBody = termLower.substring(colonIdx + 1).trim()
        } else {
            queryNs = null
            queryBody = termLower
        }
        if (queryBody.isEmpty()) return false

        val canTranslate = EhTagDatabase.isInitialized()

        for (tag in tags) {
            val tagLower = tag.lowercase(Locale.ROOT)
            val tagColon = tagLower.indexOf(':')
            val tagNs = if (tagColon > 0) tagLower.substring(0, tagColon) else ""
            val tagBody = if (tagColon > 0) tagLower.substring(tagColon + 1) else tagLower

            if (queryNs != null) {
                if (tagNs != queryNs && EhTagDatabase.namespaceToPrefix(tagNs) != queryNs) {
                    continue
                }
                if (tagBody.contains(queryBody)) return true
                if (canTranslate) {
                    val translated = getCachedTranslation(tagLower, tagNs, tagBody)
                    if (translated.isNotEmpty() && translated.contains(queryBody)) {
                        return true
                    }
                }
            } else {
                if (tagLower.contains(queryBody)) return true
                if (canTranslate) {
                    val translated = getCachedTranslation(tagLower, tagNs, tagBody)
                    if (translated.isNotEmpty() && translated.contains(queryBody)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun getCachedTranslation(tagLower: String, tagNs: String, tagBody: String): String {
        translationCache[tagLower]?.let { return it }
        val prefix = if (tagNs.isNotEmpty()) EhTagDatabase.namespaceToPrefix(tagNs) ?: tagNs else null
        val translated = try {
            if (prefix != null) {
                EhTagDatabase.getTranslation(prefix, tagBody)
            } else {
                EhTagDatabase.getTranslation(tag = tagBody)
            }
        } catch (_: Throwable) {
            null
        }?.lowercase(Locale.ROOT).orEmpty()
        translationCache[tagLower] = translated
        return translated
    }

    private fun canPostNotification(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannel(context: Context) {
        val channel = NotificationChannelCompat.Builder(
            CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_LOW,
        )
            .setName(context.getString(R.string.download_tag_sync_channel))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    private fun showProgressNotification(context: Context, processed: Int, total: Int) {
        if (!canPostNotification(context)) return
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.v_download_x24)
            .setContentTitle(context.getString(R.string.download_tag_sync_title))
            .setContentText(context.getString(R.string.download_tag_sync_progress, processed, total))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), processed.coerceAtLeast(0), total <= 0)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun showDoneNotification(context: Context, processed: Int, total: Int) {
        if (!canPostNotification(context)) return
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.v_download_x24)
            .setContentTitle(context.getString(R.string.download_tag_sync_done_title))
            .setContentText(context.getString(R.string.download_tag_sync_done_text, processed, total))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun cancelNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }
}
