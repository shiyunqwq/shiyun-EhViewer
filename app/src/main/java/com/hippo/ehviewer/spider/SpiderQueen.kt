/*
 * Copyright 2016 Hippo Seven
 * Rewrite with Kotlin coroutines, Tarsin Norbin 2023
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
package com.hippo.ehviewer.spider

import android.util.Log
import androidx.annotation.IntDef
import androidx.collection.LongSparseArray
import androidx.collection.set
import coil3.BitmapImage
import com.hippo.ehviewer.GetText
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils.isExHentai
import com.hippo.ehviewer.client.EhUtils.isMPVAvailable
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.exception.QuotaExceededException
import com.hippo.ehviewer.client.parser.GalleryDetailParser
import com.hippo.ehviewer.client.parser.GalleryPageUrlParser
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.GalleryUpgradeHelper
import com.hippo.ehviewer.notification.EhAlertNotifier
import com.hippo.image.Image
import com.hippo.unifile.UniFile
import com.hippo.util.ExceptionUtils
import com.hippo.util.LowSpeedException
import com.hippo.util.launchIO
import com.hippo.util.runSuspendCatching
import com.hippo.util.withUIContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.coroutines.executeAsync
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import com.hippo.ehviewer.EhApplication.Companion.okHttpClient as plainTextOkHttpClient

class SpiderQueen private constructor(val galleryInfo: GalleryInfo) : CoroutineScope {
    override val coroutineContext = Dispatchers.IO + Job()

    @Volatile
    lateinit var mPageStateArray: IntArray
    lateinit var mSpiderInfo: SpiderInfo

    val mSpiderDen: SpiderDen = SpiderDen(galleryInfo)
    private val mPageStateLock = Any()
    private val mDownloadedPages = AtomicInteger(0)
    private val mFinishedPages = AtomicInteger(0)
    private val mSpiderListeners: MutableList<OnSpiderListener> = ArrayList()

    private var mOldDownloadDir: UniFile? = null
    private var mOldHashMap: MutableMap<String, Int>? = null
    private var mReadReference = 0

    @Volatile
    private var mDownloadReference = 0
    private val mImageUrls = hashMapOf<Long, String>()

    @Volatile
    private var prepareFailed = false
    private val autoMergeLock = Mutex()

    @Volatile
    var completedUpgradeFrom: Long? = null

    fun addOnSpiderListener(listener: OnSpiderListener) {
        val alreadyFailed = synchronized(mSpiderListeners) {
            mSpiderListeners.add(listener)
            prepareFailed
        }
        if (alreadyFailed && mDownloadReference > 0) {
            listener.onFinish(0, 0, -1)
        }
    }

    fun removeOnSpiderListener(listener: OnSpiderListener) {
        synchronized(mSpiderListeners) { mSpiderListeners.remove(listener) }
    }

    private fun notifyGetPages(pages: Int) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach { it.onGetPages(pages) }
        }
    }

    fun notifyGet509(index: Int) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach { it.onGet509(index) }
        }
    }

    fun notifyPageDownload(index: Int, contentLength: Long, receivedSize: Long, bytesRead: Int) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onPageDownload(
                    index,
                    contentLength,
                    receivedSize,
                    bytesRead,
                )
            }
        }
    }

    private fun notifyPageSuccess(index: Int) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onPageSuccess(
                    index,
                    mFinishedPages.get(),
                    mDownloadedPages.get(),
                    mPageStateArray.size,
                )
            }
        }
    }

    private fun notifyPageFailure(index: Int, error: String?) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onPageFailure(
                    index,
                    error,
                    mFinishedPages.get(),
                    mDownloadedPages.get(),
                    mPageStateArray.size,
                )
            }
        }
    }

    private fun notifyAllPageDownloaded() {
        mWorkerScope.restoreHathRegionIfNeeded()
        val finished = mFinishedPages.get()
        val total = mPageStateArray.size
        if (finished == total) {
            completedUpgradeFrom = mSpiderInfo.upgradeFrom
            mSpiderInfo.upgradeFrom = null
        }
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onFinish(
                    finished,
                    mDownloadedPages.get(),
                    total,
                )
            }
        }
    }

    fun notifyGetImageSuccess(index: Int, image: Image) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onGetImageSuccess(index, image)
            }
        }
    }

    fun notifyGetImageFailure(index: Int, error: String) {
        synchronized(mSpiderListeners) {
            mSpiderListeners.forEach {
                it.onGetImageFailure(index, error)
            }
        }
    }

    private var downloadMode = false
    val isReady
        get() = this::mSpiderInfo.isInitialized && this::mPageStateArray.isInitialized

    @Synchronized
    private fun updateMode() {
        if (!isReady) return
        val mode: Int = if (mDownloadReference > 0) {
            MODE_DOWNLOAD
        } else {
            MODE_READ
        }
        mSpiderDen.mode = mode

        // Update download page
        val intoDownloadMode = mode == MODE_DOWNLOAD
        if (intoDownloadMode && !downloadMode) {
            // Clear download state
            synchronized(mPageStateLock) {
                val temp: IntArray = mPageStateArray
                var i = 0
                val n = temp.size
                while (i < n) {
                    val oldState = temp[i]
                    if (STATE_DOWNLOADING != oldState) {
                        temp[i] = STATE_NONE
                    }
                    i++
                }
                mDownloadedPages.lazySet(0)
                mFinishedPages.lazySet(0)
            }
            mWorkerScope.enterDownloadMode()
        } else if (!intoDownloadMode && downloadMode) {
            mWorkerScope.exitDownloadMode()
        }
        downloadMode = intoDownloadMode
    }

    private fun resetStates() {
        synchronized(mPageStateLock) {
            if (this::mPageStateArray.isInitialized) {
                mPageStateArray.fill(STATE_NONE)
            }
            mDownloadedPages.set(0)
            mFinishedPages.set(0)
        }
        mWorkerScope.clearRAList()
    }

    private fun setMode(@Mode mode: Int) {
        when (mode) {
            MODE_READ -> mReadReference++
            MODE_DOWNLOAD -> mDownloadReference++
        }
        check(mDownloadReference <= 1) { "mDownloadReference can't more than 1" }
    }

    private fun clearMode(@Mode mode: Int) {
        when (mode) {
            MODE_READ -> mReadReference--
            MODE_DOWNLOAD -> mDownloadReference--
        }
        check(!(mReadReference < 0 || mDownloadReference < 0)) { "Mode reference < 0" }
    }

    private val prepareJob = launch(Dispatchers.IO, CoroutineStart.LAZY) { doPrepare() }

    private fun notifyPrepareFailed() {
        val listeners = synchronized(mSpiderListeners) {
            prepareFailed = true
            if (mDownloadReference > 0) mSpiderListeners.toList() else emptyList()
        }
        listeners.forEach {
            it.onFinish(0, 0, -1)
        }
    }

    private suspend fun doPrepare() {
        mSpiderDen.downloadDir = SpiderDen.getGalleryDownloadDir(galleryInfo.gid)?.takeIf { it.isDirectory }
        val spiderInfo = readSpiderInfoFromLocal() ?: readSpiderInfoFromInternet()
        if (spiderInfo == null || spiderInfo.pages <= 0) {
            notifyPrepareFailed()
            return
        }
        mSpiderInfo = spiderInfo
        mPageStateArray = IntArray(mSpiderInfo.pages)
        prepareUpgrade()
        notifyGetPages(mSpiderInfo.pages)
    }

    private suspend fun prepareUpgrade() {
        val upgradeFromGid = mSpiderInfo.upgradeFrom ?: return
        mOldDownloadDir = SpiderDen.getGalleryDownloadDir(upgradeFromGid)?.takeIf { it.isDirectory }
        val oldSpiderInfoFile = mOldDownloadDir?.findFile(SPIDER_INFO_FILENAME)
        val oldSpiderInfo = oldSpiderInfoFile?.let { readFromUniFile(it) } ?: readFromCache(upgradeFromGid)
        if (oldSpiderInfo != null && oldSpiderInfo.gid == upgradeFromGid) {
            if (oldSpiderInfo.pTokenMap.size != oldSpiderInfo.pages && !oldSpiderInfo.token.isNullOrEmpty()) {
                getPTokenFromMultiPageViewer(
                    oldSpiderInfo.gid,
                    oldSpiderInfo.token!!,
                    oldSpiderInfo,
                )
                if (oldSpiderInfo.pTokenMap.size == oldSpiderInfo.pages) {
                    oldSpiderInfoFile?.let { oldSpiderInfo.saveToUniFile(it) }
                    oldSpiderInfo.saveToCache()
                }
            }
            mOldHashMap = oldSpiderInfo.pTokenMap.entries.associateBy({ it.value }, { it.key }).toMutableMap()
        }
    }

    private suspend fun ensureAutoMergeUpgrade() {
        autoMergeLock.withLock {
            if (!isReady || mDownloadReference <= 0) return
            val existingUpgradeFrom = mSpiderInfo.upgradeFrom
            if (existingUpgradeFrom != null && existingUpgradeFrom != galleryInfo.gid) {
                if (mOldDownloadDir == null && mOldHashMap == null) {
                    prepareUpgrade()
                }
                withUIContext {
                    if (DownloadManager.containDownloadInfo(existingUpgradeFrom)) {
                        DownloadManager.attachAutoMergeUpgrade(existingUpgradeFrom, galleryInfo.gid)
                    }
                }
                DownloadManager.clearPendingUpgradeFrom(galleryInfo.gid)
                return
            }

            val hasLocalDownloadFile = mSpiderDen.downloadDir?.findFile(SPIDER_INFO_FILENAME) != null
            val oldGid = DownloadManager.getPendingUpgradeFrom(galleryInfo.gid)
                ?.takeIf { it > 0L && it != galleryInfo.gid }
                ?: GalleryUpgradeHelper.findOlderVersionInDownloads(
                    galleryInfo,
                    mSpiderInfo,
                    hasLocalDownloadFile,
                )
                ?: return

            val oldQueen = withUIContext { getActiveSpiderQueen(oldGid) }
            oldQueen?.flushSpiderInfoNow()
            val oldStartPage = GalleryUpgradeHelper.readStartPage(oldGid)
            val maxPageIndex = (mSpiderInfo.pages - 1).coerceAtLeast(0)
            mSpiderInfo.upgradeFrom = oldGid
            mSpiderInfo.startPage = maxOf(mSpiderInfo.startPage, oldStartPage).coerceIn(0, maxPageIndex)
            if (mSpiderDen.downloadDir == null) {
                mSpiderDen.mode = MODE_DOWNLOAD
            }
            writeSpiderInfoToLocal()
            DownloadManager.clearPendingUpgradeFrom(galleryInfo.gid)
            withUIContext {
                DownloadManager.attachAutoMergeUpgrade(oldGid, galleryInfo.gid)
            }
            prepareUpgrade()
        }
    }

    suspend fun awaitReady(): Boolean {
        prepareJob.join()
        return isReady
    }

    suspend fun awaitStartPage(): Int {
        prepareJob.join()
        if (!isReady) return 0
        return mSpiderInfo.startPage
    }

    private fun stop() {
        val queenScope = this
        launchIO {
            queenScope.cancel()
            runCatching {
                writeSpiderInfoToLocal()
            }.onFailure {
                it.printStackTrace()
            }
        }
    }

    val size
        get() = mPageStateArray.size

    fun getImageUrl(index: Int): String? = synchronized(mImageUrls) {
        return mImageUrls[index.toLong()]
    }

    fun forceRequest(index: Int) {
        request(index, true)
    }

    fun request(index: Int) {
        request(index, false)
    }

    private fun getPageState(index: Int): Int {
        synchronized(mPageStateLock) {
            return if (index >= 0 && index < mPageStateArray.size) {
                mPageStateArray[index]
            } else {
                STATE_NONE
            }
        }
    }

    fun cancelRequest(index: Int) {
        mWorkerScope.cancelDecode(index)
    }

    fun preloadPages(pages: List<Int>, pair: Pair<Int, Int>) {
        mWorkerScope.updateRAList(pages, pair, preload = true)
        mWorkerScope.preDecodeLocal(pages.take(4))
    }

    private fun request(index: Int, force: Boolean) {
        // Get page state
        val state = getPageState(index)

        // Fix state for force
        if (force && (state == STATE_FINISHED || state == STATE_FAILED)) {
            // Update state to none at once
            updatePageState(index, STATE_NONE)
        }
        if (force) {
            mWorkerScope.cancelAllWaitingPreloads()
        }
        mWorkerScope.launch(index, force)
    }

    suspend fun downloadOriginal(index: Int, dir: UniFile, filename: String): UniFile? {
        val pToken = getPToken(index) ?: return null
        val pageUrl = EhUrl.getPageUrl(mSpiderInfo.gid, index, pToken)
        val originImageUrl = EhEngine.getGalleryPage(pageUrl, mSpiderInfo.gid, mSpiderInfo.token)
            .originImageUrl ?: return save(index, dir, filename)
        return runSuspendCatching {
            val targetImageUrl = EhEngine.getOriginalImageUrl(originImageUrl, pageUrl)
            mSpiderDen.saveImageFromUrl(targetImageUrl, pageUrl, dir, filename)
        }.onFailure {
            it.printStackTrace()
        }.getOrNull()
    }

    fun save(index: Int, file: UniFile): Boolean {
        val state = getPageState(index)
        return if (STATE_FINISHED != state) {
            false
        } else {
            mSpiderDen.saveToUniFile(index, file)
        }
    }

    fun save(index: Int, dir: UniFile, filename: String): UniFile? {
        val state = getPageState(index)
        if (STATE_FINISHED != state) {
            return null
        }
        val ext = mSpiderDen.getExtension(index)
        val dst = dir.subFile(if (null != ext) "$filename.$ext" else filename) ?: return null
        return if (!mSpiderDen.saveToUniFile(index, dst)) null else dst
    }

    fun getExtension(index: Int): String? {
        val state = getPageState(index)
        return if (STATE_FINISHED != state) {
            null
        } else {
            mSpiderDen.getExtension(index)
        }
    }

    val startPage: Int
        get() = mSpiderInfo.startPage

    fun putStartPage(page: Int) {
        mSpiderInfo.startPage = page
    }

    private fun readSpiderInfoFromLocal(): SpiderInfo? = mSpiderDen.downloadDir?.run {
        findFile(SPIDER_INFO_FILENAME)?.let { file ->
            readFromUniFile(file)?.takeIf {
                it.gid == galleryInfo.gid && it.token == galleryInfo.token
            }
        }
    }
        ?: readFromCache(galleryInfo.gid)?.takeIf { it.gid == galleryInfo.gid && it.token == galleryInfo.token }

    private fun isIpBanned(code: Int, body: String): Boolean {
        if (code == 429 ||
            body.contains("Your IP address has been temporarily banned", ignoreCase = true) ||
            body.contains("excessive pageloads", ignoreCase = true)
        ) {
            EhAlertNotifier.notifyIpBanned(body)
            return true
        }
        if (body.isEmpty() && !isExHentai) return true
        return false
    }

    private fun parseBanWaitMs(body: String): Long {
        var seconds = 0L
        PATTERN_BAN_DAYS.find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { seconds += it * 86400L }
        PATTERN_BAN_HOURS.find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { seconds += it * 3600L }
        PATTERN_BAN_MINUTES.find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { seconds += it * 60L }
        PATTERN_BAN_SECONDS.find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { seconds += it }
        if (seconds <= 0L) {
            return DEFAULT_BAN_RETRY_DELAY_MS
        }
        return ((seconds + 5L) * 1000L).coerceIn(MIN_BAN_RETRY_DELAY_MS, MAX_BAN_RETRY_DELAY_MS)
    }

    private suspend fun readSpiderInfoFromInternet(): SpiderInfo? {
        val url = EhUrl.getGalleryDetailUrl(
            galleryInfo.gid,
            galleryInfo.token,
            0,
            false,
            GET_FULL_HASH,
        )
        var banRetries = 0
        while (true) {
            val request = EhRequestBuilder(url, EhUrl.referer).build()
            var banWaitMs: Long? = null
            val result = runSuspendCatching {
                plainTextOkHttpClient.newCall(request).executeAsync().use { response ->
                    val body = response.body.string()
                    if (isIpBanned(response.code, body)) {
                        if (mDownloadReference > 0 && banRetries < MAX_BAN_RETRIES) {
                            banWaitMs = parseBanWaitMs(body)
                        }
                        return@use null
                    }
                    val pages = GalleryDetailParser.parsePages(body)
                    val parentUrl = GalleryDetailParser.parseParent(body).orEmpty()
                    val spiderInfo = SpiderInfo(galleryInfo.gid, galleryInfo.token, pages, parentUrl = parentUrl)
                    readPreviews(body, 0, spiderInfo)
                    spiderInfo
                }
            }.onFailure {
                it.printStackTrace()
            }.getOrNull()
            if (result != null) {
                return result
            }
            val waitMs = banWaitMs ?: return null
            banRetries++
            Log.w(
                WORKER_DEBUG_TAG,
                "IP temporarily banned while preparing gallery ${galleryInfo.gid}, retrying in ${waitMs / 1000}s (attempt $banRetries/$MAX_BAN_RETRIES)",
            )
            delay(waitMs)
        }
    }

    private suspend fun getPTokenFromMultiPageViewer(gid: Long, token: String, spiderInfo: SpiderInfo) {
        if (!isMPVAvailable) return
        runSuspendCatching {
            EhEngine.getPTokenFromMultiPageViewer(
                gid,
                token,
                GET_FULL_HASH,
            ).forEachIndexed { index, pToken ->
                spiderInfo.pTokenMap[index] = pToken
            }
        }.onFailure {
            it.printStackTrace()
        }
    }

    private suspend fun getPTokenFromMultiPageViewer(index: Int): String? {
        getPTokenFromMultiPageViewer(galleryInfo.gid, galleryInfo.token!!, mSpiderInfo)
        return mSpiderInfo.pTokenMap[index]
    }

    private suspend fun getPTokenFromInternet(index: Int): String? {
        // Check previewIndex
        val previewIndex = if (mSpiderInfo.previewPerPage >= 0) {
            (index / mSpiderInfo.previewPerPage).coerceAtMost(mSpiderInfo.previewPages.takeIf { it > 0 }?.minus(1) ?: Int.MAX_VALUE)
        } else {
            0
        }
        val url = EhUrl.getGalleryDetailUrl(
            galleryInfo.gid,
            galleryInfo.token,
            previewIndex,
            false,
            GET_FULL_HASH,
        )
        val request = EhRequestBuilder(url, EhUrl.referer).build()
        return runSuspendCatching {
            plainTextOkHttpClient.newCall(request).executeAsync().use { response ->
                val body = response.body.string()
                if (isIpBanned(response.code, body)) return@use null
                readPreviews(body, previewIndex, mSpiderInfo)
                mSpiderInfo.pTokenMap[index]
            }
        }.getOrElse {
            it.printStackTrace()
            null
        }
    }

    suspend fun getPToken(index: Int): String? {
        if (index !in 0 until size) return null
        return mSpiderInfo.pTokenMap[index]
            ?: getPTokenFromMultiPageViewer(index)
            ?: getPTokenFromInternet(index)
            // Preview size may changed, so try to get pToken twice
            ?: getPTokenFromInternet(index)
    }

    @Synchronized
    private fun writeSpiderInfoToLocal() {
        if (!isReady) return
        mSpiderDen.downloadDir?.run { createFile(SPIDER_INFO_FILENAME)?.also { mSpiderInfo.saveToUniFile(it) } }
        mSpiderInfo.saveToCache()
    }

    fun flushSpiderInfoNow() {
        runCatching {
            writeSpiderInfoToLocal()
        }.onFailure {
            it.printStackTrace()
        }
    }

    private fun isStateDone(state: Int): Boolean = state == STATE_FINISHED || state == STATE_FAILED

    fun updatePageState(index: Int, @State state: Int, error: String? = null) {
        var oldState: Int
        synchronized<Unit>(mPageStateLock) {
            oldState = mPageStateArray[index]
            mPageStateArray[index] = state
            if (!isStateDone(oldState) && isStateDone(state)) {
                mDownloadedPages.incrementAndGet()
            } else if (isStateDone(oldState) && !isStateDone(state)) {
                mDownloadedPages.decrementAndGet()
            }
            if (oldState != STATE_FINISHED && state == STATE_FINISHED) {
                mFinishedPages.incrementAndGet()
            } else if (oldState == STATE_FINISHED && state != STATE_FINISHED) {
                mFinishedPages.decrementAndGet()
            }
        }

        // Notify listeners
        if (state == STATE_FAILED) {
            notifyPageFailure(index, error)
        } else if (state == STATE_FINISHED) {
            notifyPageSuccess(index)
        }
        if (mDownloadedPages.get() == size) {
            if (mFinishedPages.get() < size && mDownloadReference > 0 && mWorkerScope.isInDownloadMode()) {
                mWorkerScope.scheduleRetryFailedPages()
            } else {
                notifyAllPageDownloaded()
            }
        }
    }

    @IntDef(MODE_READ, MODE_DOWNLOAD)
    @Retention
    annotation class Mode

    @IntDef(STATE_NONE, STATE_DOWNLOADING, STATE_FINISHED, STATE_FAILED)
    @Retention(AnnotationRetention.SOURCE)
    annotation class State
    interface OnSpiderListener {
        fun onGetPages(pages: Int)
        fun onGet509(index: Int)
        fun onPageDownload(index: Int, contentLength: Long, receivedSize: Long, bytesRead: Int)
        fun onPageSuccess(index: Int, finished: Int, downloaded: Int, total: Int)
        fun onPageFailure(index: Int, error: String?, finished: Int, downloaded: Int, total: Int)
        fun onFinish(finished: Int, downloaded: Int, total: Int)
        fun onGetImageSuccess(index: Int, image: Image?)
        fun onGetImageFailure(index: Int, error: String?)
    }

    private val mWorkerScope = object {
        private val mFetcherJobMap = hashMapOf<Int, Job>()
        private val mSemaphore = Semaphore(Settings.downloadThreadCount)
        private val mPendingPreloads = mutableListOf<Job>()
        private val pTokenLock = Mutex()
        private var showKey: String? = null
        private val showKeyLock = Mutex()
        private val mDownloadDelay = Settings.downloadDelay.milliseconds
        private val downloadTimeout = Settings.downloadTimeout.seconds
        private var lastRequestTime = TimeSource.Monotonic.markNow()

        @Volatile
        private var isDownloadMode = false
        private val mRetryLock = Any()
        private var mRetryJob: Job? = null
        private var mRetryRound = 0
        private var mLastRetryFinished = -1
        private val mSkipHathChains = ConcurrentHashMap<Int, MutableList<String>>()

        @Volatile
        private var mSwitchedToSecondaryHath = false

        fun isInDownloadMode(): Boolean = isDownloadMode

        fun restoreHathRegionIfNeeded() {
            if (mSwitchedToSecondaryHath) {
                mSwitchedToSecondaryHath = false
                launchIO { HathRegionSwitcher.restorePrimaryOrOriginal() }
            }
        }

        @Synchronized
        fun exitDownloadMode() {
            isDownloadMode = false
            synchronized(mRetryLock) {
                mRetryJob?.cancel()
                mRetryJob = null
                mRetryRound = 0
                mLastRetryFinished = -1
            }
            mSkipHathChains.clear()
            if (mSwitchedToSecondaryHath) {
                mSwitchedToSecondaryHath = false
                launchIO { HathRegionSwitcher.restorePrimaryOrOriginal() }
            }
        }

        fun scheduleRetryFailedPages() {
            synchronized(mRetryLock) {
                if (mRetryJob?.isActive == true) return
                mRetryJob = launch {
                    try {
                        val currentFinished = mFinishedPages.get()
                        if (currentFinished > mLastRetryFinished) {
                            mRetryRound = 0
                            mLastRetryFinished = currentFinished
                        } else {
                            mRetryRound++
                        }
                        val delayMs = when (mRetryRound) {
                            0 -> 1_000L
                            1 -> 3_000L
                            2 -> 6_000L
                            3 -> 12_000L
                            else -> 20_000L
                        }
                        delay(delayMs)
                        if (mDownloadReference <= 0 || !isDownloadMode) return@launch

                        showKeyLock.withLock {
                            showKey = null
                        }

                        val failedIndices = ArrayList<Int>()
                        synchronized(mPageStateLock) {
                            for (i in 0 until size) {
                                if (mPageStateArray[i] == STATE_FAILED) {
                                    mPageStateArray[i] = STATE_NONE
                                    failedIndices.add(i)
                                }
                            }
                            if (failedIndices.isNotEmpty()) {
                                mDownloadedPages.addAndGet(-failedIndices.size)
                            }
                        }

                        if (failedIndices.isEmpty()) {
                            if (mFinishedPages.get() == size && mDownloadedPages.get() == size) {
                                notifyAllPageDownloaded()
                            }
                            return@launch
                        }

                        val prevJobs = synchronized(mFetcherJobMap) {
                            failedIndices.mapNotNull { mFetcherJobMap[it] }
                        }
                        prevJobs.forEach { it.join() }
                        if (mDownloadReference <= 0 || !isDownloadMode) return@launch

                        var regionSwitched = false
                        val secondaryRegion = Settings.secondaryHathRegion
                        if (secondaryRegion.isNotBlank()) {
                            val useSecondary = (mRetryRound % 2 == 0)
                            regionSwitched = if (useSecondary) {
                                HathRegionSwitcher.switchRegion(secondaryRegion).also { switched ->
                                    if (switched) mSwitchedToSecondaryHath = true
                                }
                            } else {
                                HathRegionSwitcher.restorePrimaryOrOriginal().also { restored ->
                                    if (restored) mSwitchedToSecondaryHath = false
                                }
                            }
                            if (regionSwitched) {
                                failedIndices.forEach { mSkipHathChains.remove(it) }
                            }
                        }

                        synchronized(mFetcherJobMap) {
                            for (index in failedIndices) {
                                if (mFetcherJobMap[index]?.isActive != true) {
                                    doLaunchDownloadJob(
                                        index,
                                        force = false,
                                        useLastSkipHath = !regionSwitched,
                                    )
                                }
                            }
                        }
                    } finally {
                        val shouldReschedule = synchronized(mRetryLock) {
                            mRetryJob = null
                            mDownloadReference > 0 &&
                                isDownloadMode &&
                                mDownloadedPages.get() == size &&
                                mFinishedPages.get() < size
                        }
                        if (shouldReschedule) {
                            scheduleRetryFailedPages()
                        }
                    }
                }
            }
        }

        fun cancelDecode(index: Int) {
            decoder.cancel(index)
        }

        fun preDecodeLocal(pages: List<Int>) {
            if (pages.isEmpty()) return
            launch {
                for (p in pages) {
                    if (p in 0 until size && p in mSpiderDen) {
                        decoder.launch(p)
                    }
                }
            }
        }

        fun cancelAllWaitingPreloads() {
            val jobs = synchronized(mPendingPreloads) { mPendingPreloads.toList() }
            jobs.forEach { it.cancel(CancellationException(PREEMPTED_BY_FOREGROUND)) }
        }

        @Synchronized
        fun enterDownloadMode() {
            if (isDownloadMode) return
            isDownloadMode = true
            updateRAListInternal((0 until size).toList())
        }

        fun updateRAList(list: List<Int>, cancelBounds: Pair<Int, Int> = 0 to Int.MAX_VALUE, preload: Boolean = false) {
            if (isDownloadMode) return
            updateRAListInternal(list, cancelBounds, preload)
        }

        private fun updateRAListInternal(
            list: List<Int>,
            cancelBounds: Pair<Int, Int> = 0 to Int.MAX_VALUE,
            preload: Boolean = false,
        ) {
            synchronized(mFetcherJobMap) {
                mFetcherJobMap.forEach { (i, job) ->
                    if (i < cancelBounds.first || i > cancelBounds.second) {
                        job.cancel()
                    }
                }
                list.forEach {
                    if (mFetcherJobMap[it]?.isActive != true) {
                        doLaunchDownloadJob(it, false, preload)
                    }
                }
            }
        }

        fun clearRAList() {
            synchronized(mRetryLock) {
                mRetryJob?.cancel()
                mRetryJob = null
                mRetryRound = 0
                mLastRetryFinished = -1
            }
            mSkipHathChains.clear()
            synchronized(mFetcherJobMap) {
                mFetcherJobMap.forEach { (_, job) ->
                    job.cancel()
                }
                mFetcherJobMap.clear()
            }
        }

        private fun doLaunchDownloadJob(
            index: Int,
            force: Boolean,
            preload: Boolean = false,
            useLastSkipHath: Boolean = false,
        ) {
            val state = mPageStateArray[index]
            if (!force && state == STATE_FINISHED) return
            val currentJob = mFetcherJobMap[index]
            val skipHath = force && currentJob?.isActive == true
            if (force) currentJob?.cancel(CancellationException(FORCE_RETRY))
            if (currentJob?.isActive != true) {
                mFetcherJobMap[index] = launch {
                    runCatching {
                        if (preload) {
                            try {
                                synchronized(mPendingPreloads) { mPendingPreloads.add(coroutineContext[Job]!!) }
                                while (!mSemaphore.tryAcquire()) {
                                    ensureActive()
                                    delay(100)
                                }
                            } finally {
                                synchronized(mPendingPreloads) { mPendingPreloads.remove(coroutineContext[Job]!!) }
                            }
                        } else {
                            mSemaphore.acquire()
                        }
                        try {
                            doInJob(index, force, skipHath, useLastSkipHath)
                        } finally {
                            mSemaphore.release()
                        }
                    }.onFailure {
                        if (it is CancellationException && it !is TimeoutCancellationException) {
                            if (mReadReference > 0 && it.message != PREEMPTED_BY_FOREGROUND) {
                                Log.d(WORKER_DEBUG_TAG, "Download image $index cancelled")
                                if (it.message != FORCE_RETRY) {
                                    updatePageState(index, STATE_FAILED, "Cancelled")
                                }
                            }
                            throw it
                        }
                        val errorMessage = ExceptionUtils.getReadableString(it)
                        if (errorMessage == "Invalid page.") {
                            mSpiderInfo.pTokenMap.remove(index)
                        }
                        updatePageState(index, STATE_FAILED, errorMessage)
                    }
                }
            }
        }

        fun launch(index: Int, force: Boolean = false) {
            check(index in 0 until size)
            if (!isDownloadMode || force) {
                synchronized(mFetcherJobMap) {
                    doLaunchDownloadJob(index, force, useLastSkipHath = force)
                }
            }
            if (force) decoder.cancel(index)
            decoder.launch(index)
        }

        private suspend fun doInJob(
            index: Int,
            force: Boolean,
            skipHath: Boolean,
            useLastSkipHath: Boolean = false,
        ) {
            val previousPToken: String?
            val pToken: String
            pTokenLock.withLock {
                if (!force && index in mSpiderDen) {
                    mSkipHathChains.remove(index)
                    return updatePageState(index, STATE_FINISHED)
                }
                pToken = try {
                    withTimeout(PAGE_FETCH_TIMEOUT) { getPToken(index) }
                } catch (_: TimeoutCancellationException) {
                    null
                } ?: return updatePageState(index, STATE_FAILED, PTOKEN_FAILED_MESSAGE)
                previousPToken = try {
                    withTimeout(PAGE_FETCH_TIMEOUT) { getPToken(index - 1) }
                } catch (_: TimeoutCancellationException) {
                    null
                }

                mOldDownloadDir?.let { oldDir ->
                    (mOldHashMap?.get(pToken) ?: mOldHashMap?.get(pToken.take(10)))?.let { oldIndex ->
                        if (mSpiderDen.copyFromUniFileToDownloadDir(oldDir, oldIndex, index)) {
                            mSkipHathChains.remove(index)
                            return updatePageState(index, STATE_FINISHED)
                        }
                    }
                }

                // The lock for delay should be acquired before anything else to maintain FIFO order
                delay(mDownloadDelay - lastRequestTime.elapsedNow())
                lastRequestTime = TimeSource.Monotonic.markNow()
            }
            updatePageState(index, STATE_DOWNLOADING)

            var errorMessage: String? = null
            val nlChain = ArrayList<String>().apply {
                if (useLastSkipHath) {
                    mSkipHathChains[index]?.let { saved ->
                        synchronized(saved) { addAll(saved) }
                    }
                }
            }
            var currentSkipHathKey: String? = null
            var originImageUrl: String? = null
            var forceHtml = nlChain.isNotEmpty()

            fun recordFailedSkipHathKey(key: String?) {
                if (key.isNullOrEmpty()) return
                if (key !in nlChain) {
                    if (nlChain.size >= MAX_NL_CHAIN_SIZE) {
                        nlChain.removeAt(0)
                    }
                    nlChain.add(key)
                }
                val saved = mSkipHathChains.computeIfAbsent(index) { mutableListOf() }
                synchronized(saved) {
                    saved.clear()
                    saved.addAll(nlChain)
                }
            }

            runSuspendCatching {
                var retries = 0
                var badHostSkips = 0
                while (retries < 3) {
                    var imageUrl: String? = null
                    var localShowKey: String?

                    showKeyLock.withLock {
                        localShowKey = showKey
                        if (localShowKey == null || forceHtml) {
                            val pageUrl = appendNlChain(
                                EhUrl.getPageUrl(mSpiderInfo.gid, index, pToken),
                                nlChain,
                            )
                            withTimeout(PAGE_FETCH_TIMEOUT) {
                                EhEngine.getGalleryPage(pageUrl, mSpiderInfo.gid, mSpiderInfo.token)
                            }.let { result ->
                                    check509(result.imageUrl)
                                    imageUrl = result.imageUrl
                                    currentSkipHathKey = result.skipHathKey
                                    originImageUrl = result.originImageUrl
                                    localShowKey = result.showKey
                                    showKey = result.showKey
                                }
                        }
                    }

                    if (imageUrl == null) {
                        runSuspendCatching {
                            withTimeout(PAGE_FETCH_TIMEOUT) {
                                EhEngine.getGalleryPageApi(
                                    mSpiderInfo.gid,
                                    index,
                                    pToken,
                                    localShowKey,
                                    previousPToken,
                                )
                            }
                        }.getOrElse {
                            forceHtml = true
                            retries++
                            continue
                        }.let {
                            check509(it.imageUrl)
                            imageUrl = it.imageUrl
                            currentSkipHathKey = it.skipHathKey
                            originImageUrl = it.originImageUrl
                        }
                    }

                    if (retries == 0 && skipHath) {
                        recordFailedSkipHathKey(currentSkipHathKey)
                        forceHtml = true
                        retries++
                        continue
                    }

                    val targetImageUrl: String?
                    val referer: String?

                    if (Settings.getDownloadOriginImage(mSpiderDen.downloadDir != null) && originImageUrl != null) {
                        forceHtml = true
                        val targetOriginUrl = if ((retries > 0 || badHostSkips > 0 || useLastSkipHath) && nlChain.isNotEmpty()) {
                            appendNlChain(originImageUrl!!, nlChain)
                        } else {
                            originImageUrl!!
                        }
                        val pageUrl = EhUrl.getPageUrl(mSpiderInfo.gid, index, pToken)
                        targetImageUrl = withTimeout(PAGE_FETCH_TIMEOUT) {
                            EhEngine.getOriginalImageUrl(targetOriginUrl, pageUrl)
                        }
                        referer = EhUrl.referer
                    } else {
                        forceHtml = true
                        targetImageUrl = imageUrl
                        referer = null
                    }
                    checkNotNull(targetImageUrl)
                    if (isBadHathHost(targetImageUrl) && !currentSkipHathKey.isNullOrEmpty() && badHostSkips < MAX_BAD_HATH_SKIPS) {
                        recordFailedSkipHathKey(currentSkipHathKey)
                        badHostSkips++
                        forceHtml = true
                        Log.d(WORKER_DEBUG_TAG, "Skip blacklisted H@H host for image $index (skip #$badHostSkips)")
                        continue
                    }
                    synchronized(mImageUrls) {
                        mImageUrls[index.toLong()] = targetImageUrl
                    }

                    runCatching {
                        Log.d(WORKER_DEBUG_TAG, "Start download image $index attempt #$retries")
                        coroutineScope {
                            val received = AtomicLong(0)
                            val watchdog = launch {
                                var lastReceived = 0L
                                var lastCheck = System.nanoTime()
                                var prevBytesDelta = 0L
                                var lowSpeedCounter = 0
                                var zeroByteCounter = 0
                                delay(2000) // Initial grace period
                                while (isActive) {
                                    delay(1000)
                                    val currentReceived = received.get()
                                    val now = System.nanoTime()
                                    val interval = now - lastCheck
                                    if (interval >= 1_000_000_000) {
                                        val currentBytesDelta = currentReceived - lastReceived
                                        val windowBytes = prevBytesDelta + currentBytesDelta
                                        val windowSeconds = (interval + 1_000_000_000).coerceAtMost(2_000_000_000) / 1_000_000_000.0
                                        val speed = (windowBytes / windowSeconds).toLong()
                                        val minSpeed = Settings.timeoutSpeed.toLong() * 1024
                                        if (currentReceived == 0L) {
                                            zeroByteCounter++
                                            lowSpeedCounter = 0
                                            if (zeroByteCounter >= ZERO_BYTE_STALL_SECONDS) {
                                                val msg = "No data received for ${zeroByteCounter + 2}s"
                                                Log.d(WORKER_DEBUG_TAG, "Download image $index: $msg")
                                                throw LowSpeedException(targetImageUrl, 0)
                                            }
                                        } else if (minSpeed > 0 && speed < minSpeed) {
                                            zeroByteCounter = 0
                                            lowSpeedCounter++
                                            if (lowSpeedCounter >= 3) {
                                                val msg = "Speed: ${speed / 1024} KB/s < ${minSpeed / 1024} KB/s"
                                                Log.d(WORKER_DEBUG_TAG, "Download image $index: $msg")
                                                throw LowSpeedException(targetImageUrl, speed)
                                            }
                                        } else {
                                            zeroByteCounter = 0
                                            lowSpeedCounter = 0
                                        }
                                        prevBytesDelta = currentBytesDelta
                                        lastReceived = currentReceived
                                        lastCheck = now
                                    }
                                }
                            }

                            try {
                                val success = withTimeout(downloadTimeout) {
                                    mSpiderDen.makeHttpCallAndSaveImage(
                                        index,
                                        targetImageUrl,
                                        referer,
                                    ) { contentLength: Long, receivedSize: Long, bytesRead: Int ->
                                        received.set(receivedSize)
                                        notifyPageDownload(index, contentLength, receivedSize, bytesRead)
                                    }
                                }
                                check(success)
                            } finally {
                                watchdog.cancel()
                            }
                        }

                        Log.d(WORKER_DEBUG_TAG, "Download image $index succeed")
                        clearBadHathHost(targetImageUrl)
                        mSkipHathChains.remove(index)
                        updatePageState(index, STATE_FINISHED)
                        return
                    }.onFailure {
                        mSpiderDen.remove(index)
                        Log.d(WORKER_DEBUG_TAG, "Download image $index attempt #$retries failed")
                        if (it is TimeoutCancellationException || it !is CancellationException) {
                            markBadHathHost(targetImageUrl)
                            recordFailedSkipHathKey(currentSkipHathKey)
                        }
                        errorMessage = when (it) {
                            is TimeoutCancellationException -> ERROR_TIMEOUT
                            is CancellationException -> throw it
                            is LowSpeedException -> "Too slow: ${it.speed / 1024} KB/s"
                            else -> ExceptionUtils.getReadableString(it)
                        }
                    }
                    retries++
                }
            }.onFailure {
                if (it is CancellationException && it !is TimeoutCancellationException) {
                    if (mReadReference > 0 && it.message != PREEMPTED_BY_FOREGROUND) {
                        Log.d(WORKER_DEBUG_TAG, "Download image $index cancelled")
                        if (it.message != FORCE_RETRY) {
                            updatePageState(index, STATE_FAILED, "Cancelled")
                        }
                    }
                    throw it
                }
                errorMessage = if (it is TimeoutCancellationException) {
                    ERROR_TIMEOUT
                } else {
                    ExceptionUtils.getReadableString(it)
                }
                if (errorMessage == "Invalid page.") {
                    mSpiderInfo.pTokenMap.remove(index)
                }
                if (it is QuotaExceededException) notifyGet509(index)
            }
            updatePageState(index, STATE_FAILED, errorMessage)
        }

        private val decoder = object {
            private val mSemaphore = Semaphore(4)
            private val mDecodeJobMap = hashMapOf<Int, Job>()

            fun cancel(index: Int) {
                synchronized(mDecodeJobMap) {
                    mDecodeJobMap.remove(index)?.cancel()
                }
            }

            fun launch(index: Int) {
                synchronized(mDecodeJobMap) {
                    val currentJob = mDecodeJobMap[index]
                    if (currentJob?.isActive != true) {
                        mDecodeJobMap[index] = launch {
                            doInJob(index)
                        }
                    }
                }
            }

            private suspend fun doInJob(index: Int) {
                runCatching {
                    mFetcherJobMap[index]?.takeIf { it.isActive }?.join()
                    val src = mSpiderDen.getImageSource(index)
                    if (src == null) {
                        if (getPageState(index) == STATE_FINISHED) {
                            updatePageState(index, STATE_NONE)
                            request(index)
                        }
                        return
                    }
                    src.use {
                        val image = mSemaphore.withPermit { Image.decode(it) }
                        try {
                            currentCoroutineContext().ensureActive()
                        } catch (e: CancellationException) {
                            image?.recycle()
                            throw e
                        }
                        if (image == null) {
                            notifyGetImageFailure(index, DECODE_ERROR)
                        } else {
                            notifyGetImageSuccess(index, image)
                        }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    notifyGetImageFailure(index, ExceptionUtils.getReadableString(it))
                }
            }
        }
    }

    companion object {
        const val MODE_READ = 0
        const val MODE_DOWNLOAD = 1
        const val STATE_NONE = 0
        const val STATE_DOWNLOADING = 1
        const val STATE_FINISHED = 2
        const val STATE_FAILED = 3
        const val SPIDER_INFO_FILENAME = ".ehviewer"
        const val GET_FULL_HASH = true
        private val sQueenMap = LongSparseArray<SpiderQueen>()
        private val PTOKEN_FAILED_MESSAGE = GetText.getString(R.string.error_get_ptoken_error)
        private val ERROR_TIMEOUT = GetText.getString(R.string.error_timeout)
        private val DECODE_ERROR = GetText.getString(R.string.error_decoding_failed)
        private val URL_509_PATTERN = Regex("\\.org/.+/509s?\\.gif")
        private val PATTERN_BAN_DAYS = Regex("(\\d+)\\s+days?", RegexOption.IGNORE_CASE)
        private val PATTERN_BAN_HOURS = Regex("(\\d+)\\s+hours?", RegexOption.IGNORE_CASE)
        private val PATTERN_BAN_MINUTES = Regex("(\\d+)\\s+minutes?", RegexOption.IGNORE_CASE)
        private val PATTERN_BAN_SECONDS = Regex("(\\d+)\\s+seconds?", RegexOption.IGNORE_CASE)
        private const val MIN_BAN_RETRY_DELAY_MS = 15_000L
        private const val MAX_BAN_RETRY_DELAY_MS = 120_000L
        private const val DEFAULT_BAN_RETRY_DELAY_MS = 60_000L
        private const val MAX_BAN_RETRIES = 60
        private const val FORCE_RETRY = "Force retry"
        private const val PREEMPTED_BY_FOREGROUND = "Preempted by foreground request"
        private const val ZERO_BYTE_STALL_SECONDS = 8
        private val PAGE_FETCH_TIMEOUT = 15.seconds
        private const val BAD_HATH_HOST_TTL_MS = 10 * 60 * 1000L
        private const val MAX_BAD_HATH_SKIPS = 2
        private const val MAX_NL_CHAIN_SIZE = 6

        private fun appendNlChain(baseUrl: String, nlKeys: List<String>): String {
            if (nlKeys.isEmpty()) return baseUrl
            var url = baseUrl
            for (key in nlKeys) {
                url += if ("?" in url) "&nl=$key" else "?nl=$key"
            }
            return url
        }
        private const val WORKER_DEBUG_TAG = "SpiderQueenWorker"
        private val sBadHathHosts = ConcurrentHashMap<String, Long>()

        private fun extractHathHost(url: String?): String? {
            val host = url?.toHttpUrlOrNull()?.host ?: return null
            if (host.endsWith("e-hentai.org", ignoreCase = true) ||
                host.endsWith("exhentai.org", ignoreCase = true) ||
                host.endsWith("ehgt.org", ignoreCase = true)
            ) {
                return null
            }
            return host
        }

        private fun isBadHathHost(url: String?): Boolean {
            val host = extractHathHost(url) ?: return false
            val expireAt = sBadHathHosts[host] ?: return false
            if (System.currentTimeMillis() >= expireAt) {
                sBadHathHosts.remove(host, expireAt)
                return false
            }
            return true
        }

        private fun markBadHathHost(url: String?) {
            val host = extractHathHost(url) ?: return
            sBadHathHosts[host] = System.currentTimeMillis() + BAD_HATH_HOST_TTL_MS
        }

        private fun clearBadHathHost(url: String?) {
            val host = extractHathHost(url) ?: return
            sBadHathHosts.remove(host)
        }

        fun reset(gid: Long) {
            sQueenMap[gid]?.resetStates()
        }

        fun getActiveSpiderQueen(gid: Long): SpiderQueen? = sQueenMap[gid]

        private fun check509(url: String) {
            if (URL_509_PATTERN in url) {
                EhAlertNotifier.notifyQuotaExceeded()
                throw QuotaExceededException()
            }
        }

        fun obtainSpiderQueen(galleryInfo: GalleryInfo, @Mode mode: Int): SpiderQueen {
            val gid = galleryInfo.gid
            val existing = sQueenMap[gid]
            val queen = if (existing != null && !existing.prepareFailed) {
                existing
            } else {
                SpiderQueen(galleryInfo).also { sQueenMap[gid] = it }
            }
            return queen.apply {
                setMode(mode)
                prepareJob.start()
                launchIO {
                    if (awaitReady()) {
                        if (mode == MODE_DOWNLOAD) {
                            ensureAutoMergeUpgrade()
                        }
                        updateMode()
                    }
                }
            }
        }

        fun releaseSpiderQueen(queen: SpiderQueen, @Mode mode: Int) {
            queen.run {
                clearMode(mode)
                if (mReadReference == 0 && mDownloadReference == 0) {
                    stop()
                    if (sQueenMap[galleryInfo.gid] === queen) {
                        sQueenMap.remove(galleryInfo.gid)
                    }
                } else {
                    launchIO { if (awaitReady()) updateMode() }
                }
            }
        }

        fun readPreviews(body: String, index: Int, spiderInfo: SpiderInfo) {
            spiderInfo.previewPages = GalleryDetailParser.parsePreviewPages(body)
            val previewSet = GalleryDetailParser.parsePreviewSet(body)
            if (previewSet.size() > 0) {
                if (index == 0) {
                    spiderInfo.previewPerPage = previewSet.size()
                } else {
                    spiderInfo.previewPerPage = previewSet.getPosition(0) / index
                }
            }
            for (i in 0 until previewSet.size()) {
                if (GET_FULL_HASH) {
                    spiderInfo.pTokenMap[previewSet.getPosition(i)] = previewSet.getSha1At(i)
                } else {
                    GalleryPageUrlParser.parse(previewSet.getPageUrlAt(i))?.let {
                        spiderInfo.pTokenMap[it.page] = it.pToken
                    }
                }
            }
        }
    }
}