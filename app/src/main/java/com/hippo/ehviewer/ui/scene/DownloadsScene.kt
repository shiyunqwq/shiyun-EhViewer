/*
 * Copyright 2016 Hippo Seven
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
package com.hippo.ehviewer.ui.scene

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.util.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.hippo.app.CheckBoxDialogBuilder
import com.hippo.app.EditTextDialogBuilder
import com.hippo.easyrecyclerview.EasyRecyclerView
import com.hippo.easyrecyclerview.EasyRecyclerView.CustomChoiceListener
import com.hippo.easyrecyclerview.FastScroller
import com.hippo.easyrecyclerview.FastScroller.OnDragHandlerListener
import com.hippo.easyrecyclerview.HandlerDrawable
import com.hippo.easyrecyclerview.LinearDividerItemDecoration
import com.hippo.easyrecyclerview.MarginItemDecoration
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.TitleSearchHelper
import com.hippo.ehviewer.client.data.BaseGalleryInfo
import com.hippo.ehviewer.client.getThumbKey
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadManager.DownloadInfoListener
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.DownloadService.Companion.clear
import com.hippo.ehviewer.download.DownloadUpdateChecker
import com.hippo.ehviewer.download.DownloadTagStore
import com.hippo.ehviewer.download.OlderVersionMatcher
import com.hippo.ehviewer.download.DuplicateTitleFinder
import com.hippo.ehviewer.download.GalleryUpgradeHelper
import com.hippo.ehviewer.download.TitleSimilaritySorter
import com.hippo.ehviewer.spider.DownloadInfoMagics.encodeMagicRequest
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.readFromCache
import com.hippo.ehviewer.spider.readFromUniFile
import com.hippo.ehviewer.ui.GalleryActivity
import com.hippo.ehviewer.widget.SimpleRatingView
import com.hippo.scene.Announcer
import com.hippo.unifile.UniFile
import com.hippo.util.launchIO
import com.hippo.util.launchNonCancellable
import com.hippo.util.launchUI
import com.hippo.util.runSuspendCatching
import com.hippo.util.withUIContext
import com.hippo.view.ViewTransition
import com.hippo.widget.FabLayout
import com.hippo.widget.FabLayout.OnClickFabListener
import com.hippo.widget.LoadImageView
import com.hippo.widget.recyclerview.AutoStaggeredGridLayoutManager
import com.hippo.yorozuya.FileUtils
import com.hippo.yorozuya.LayoutUtils
import com.hippo.yorozuya.ObjectUtils
import com.hippo.yorozuya.ViewUtils
import com.hippo.yorozuya.collect.LongList
import rikka.core.res.resolveColor
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("RtlHardcoded")
class DownloadsScene :
    ToolbarScene(),
    DownloadInfoListener,
    OnClickFabListener,
    OnDragHandlerListener {
    private lateinit var mLabels: MutableList<String>
    private var mLabel: String? = null
    private var mList: MutableList<DownloadInfo>? = null
    private var mTip: TextView? = null
    private var mFastScroller: FastScroller? = null
    private var mRecyclerView: EasyRecyclerView? = null
    private var mViewTransition: ViewTransition? = null
    private var mFabLayout: FabLayout? = null
    private var mAdapter: DownloadAdapter? = null
    private var mItemTouchHelper: ItemTouchHelper? = null
    private var mLayoutManager: AutoStaggeredGridLayoutManager? = null
    private var mLabelAdapter: DownloadLabelAdapter? = null
    private var mLabelItemTouchHelper: ItemTouchHelper? = null
    private var mKeyword: String? = null
    private var mSort = Settings.defaultSortingMethod
    private var mType = -1
    private var mInitPosition = -1
    private var mOutdatedGids: Set<Long> = emptySet()
    private var mDuplicateGroups: Map<Long, Int> = emptyMap()
    private var mFilterJob: Job? = null
    @Volatile
    private var mIsFastScrolling = false
    private val mPageProgressDispatcher = Dispatchers.IO.limitedParallelism(2)
    private var mFetchPagesJob: Job? = null
    private var mSortJob: Job? = null
    private val mPageProgressCache = ConcurrentHashMap<Long, Pair<Int, Int>>()
    private val mPendingPageFetch = ConcurrentHashMap<Long, String>()
    private val mAttemptedPageFetch = ConcurrentHashMap.newKeySet<Long>()

    override fun getNavCheckedItem(): Int = R.id.nav_downloads

    private fun initLabels() {
        val listLabel = DownloadManager.labelList
        mLabels = ArrayList(listLabel.size + LABEL_OFFSET)
        // Add "All" and "Default" label names
        mLabels.add(getString(R.string.download_all))
        mLabels.add(getString(R.string.default_download_label_name))
        listLabel.forEach {
            mLabels.add(it.label!!)
        }
    }

    private fun handleArguments(args: Bundle?): Boolean {
        if (null == args) {
            return false
        }
        if (ACTION_CLEAR_DOWNLOAD_SERVICE == args.getString(KEY_ACTION)) {
            clear()
        }
        val gid = args.getLong(KEY_GID, -1L)
        if (-1L != gid) {
            DownloadManager.getDownloadInfo(gid)?.let {
                mLabel = it.label
                updateForLabel()
                updateView()

                // Get position
                if (null != mList) {
                    val position = mList!!.indexOf(it)
                    if (position >= 0 && null != mRecyclerView) {
                        mRecyclerView!!.scrollToPosition(position)
                    } else {
                        mInitPosition = position
                    }
                }
                return true
            }
        }
        return false
    }

    override fun onNewArguments(args: Bundle) {
        handleArguments(args)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadManager.addDownloadInfoListener(this)
        if (savedInstanceState == null) {
            onInit()
        } else {
            onRestore(savedInstanceState)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mList = null
        DownloadManager.removeDownloadInfoListener(this)
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun updateForLabel() {
        mSortJob?.cancel()
        mSortJob = null
        val list = getCurrentLabelList()

        if (mType != -1) {
            mList = ArrayList()
            list.forEach {
                if (matchFilter(it)) {
                    mList!!.add(it)
                }
            }
        } else {
            mList = ArrayList(list)
        }

        if (mSort == SORT_TITLE_SIMILARITY) {
            val snapshot = ArrayList(mList!!)
            mList = snapshot
            mAdapter?.notifyDataSetChanged()
            updateTitle()
            Settings.putRecentDownloadLabel(mLabel)
            val appContext = context?.applicationContext
            if (appContext != null && snapshot.size > 1) {
                mSortJob = lifecycleScope.launch(Dispatchers.Default) {
                    val pageCounts = resolvePageCountsForSorting(appContext, snapshot)
                    val sorted = TitleSimilaritySorter.sort(snapshot, pageCounts)
                    withUIContext {
                        if (isAdded && mSort == SORT_TITLE_SIMILARITY) {
                            mList = ArrayList(sorted)
                            mAdapter?.notifyDataSetChanged()
                            updateView()
                        }
                    }
                }
            }
            return
        }

        if (mSort == 10) {
            mList = ArrayList(mList!!.shuffled())
        } else {
            mList!!.sortWith { o1, o2 -> compareDownloadInfo(o1, o2) }
        }

        if (mType == TYPE_DUPLICATE) {
            // Put galleries of the same group next to each other,
            // keeping the selected sort order inside and between groups
            val sorted = mList!!
            val firstPosition = HashMap<Int, Int>()
            sorted.forEachIndexed { index, info ->
                firstPosition.getOrPut(mDuplicateGroups[info.gid] ?: -1) { index }
            }
            sorted.sortBy { firstPosition[mDuplicateGroups[it.gid] ?: -1] ?: 0 }
        }

        mAdapter?.notifyDataSetChanged()

        updateTitle()
        Settings.putRecentDownloadLabel(mLabel)
    }

    private suspend fun resolvePageCountsForSorting(
        appContext: Context,
        infos: List<DownloadInfo>,
    ): Map<Long, Int> = withContext(Dispatchers.IO) {
        val pagesPrefs = appContext.getSharedPreferences(PREF_DOWNLOAD_PAGES, Context.MODE_PRIVATE)
        val editor = pagesPrefs.edit()
        var prefsDirty = false
        val result = HashMap<Long, Int>(infos.size)
        for ((index, info) in infos.withIndex()) {
            if (index and 0x3F == 0) ensureActive()
            val gid = info.gid
            var pages = mPageProgressCache[gid]?.second ?: 0
            if (pages <= 0 && info.pages > 0) {
                pages = info.pages
            }
            if (pages <= 0) {
                pages = pagesPrefs.getInt(gid.toString(), 0)
            }
            if (pages <= 0) {
                val spiderInfo = SpiderDen.getGalleryDownloadDir(gid)
                    ?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
                    ?.let { readFromUniFile(it) }
                    ?: readFromCache(gid)
                if (spiderInfo != null && spiderInfo.pages > 0) {
                    pages = spiderInfo.pages
                    editor.putInt(gid.toString(), pages)
                    prefsDirty = true
                }
            }
            result[gid] = pages
        }
        if (prefsDirty) {
            editor.apply()
        }
        result
    }

    private fun getCurrentLabelList(): MutableList<DownloadInfo> {
        if (mLabel == null) {
            return DownloadManager.allDownloadInfoList
        }
        if (mLabel == getString(R.string.default_download_label_name)) {
            return DownloadManager.defaultDownloadInfoList
        }
        val list = DownloadManager.getLabelDownloadInfoList(mLabel)
        if (list == null) {
            mLabel = null
            return DownloadManager.allDownloadInfoList
        }
        return list
    }

    private fun matchFilter(info: DownloadInfo): Boolean = when (mType) {
        TYPE_KEYWORD -> mKeyword?.let { DownloadTagStore.matchesDownload(info, it) } == true
        TYPE_HAS_UPDATE -> info.gid in mOutdatedGids
        TYPE_DUPLICATE -> info.gid in mDuplicateGroups
        else -> info.state == mType
    }

    private fun applyFilterType(type: Int) {
        mType = type
        mKeyword = null
        updateForLabel()
        updateView()
    }

    private fun showHasUpdateFilterDialog() {
        val context = context ?: return
        if (mFilterJob?.isActive == true) return
        if (DownloadUpdateChecker.hasResult(context)) {
            val count = DownloadUpdateChecker.outdatedGids(context).count { DownloadManager.containDownloadInfo(it) }
            AlertDialog.Builder(context)
                .setTitle(R.string.download_filter_has_update)
                .setItems(
                    arrayOf(
                        getString(R.string.download_update_last_result, count),
                        getString(R.string.download_update_recheck),
                    ),
                ) { _: DialogInterface?, which: Int ->
                    if (which == 0) {
                        mOutdatedGids = DownloadUpdateChecker.outdatedGids(context)
                        applyFilterType(TYPE_HAS_UPDATE)
                    } else {
                        startUpdateCheck()
                    }
                }
                .show()
        } else {
            AlertDialog.Builder(context)
                .setTitle(R.string.download_filter_has_update)
                .setMessage(R.string.download_update_check_message)
                .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int -> startUpdateCheck() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showBackgroundCheckRunningDialog(context: Context) {
        AlertDialog.Builder(context)
            .setTitle(R.string.download_filter_has_update)
            .setMessage(R.string.download_update_running_in_background)
            .setPositiveButton(R.string.download_update_keep_background, null)
            .setNegativeButton(R.string.download_update_stop_background) { _: DialogInterface?, _: Int ->
                DownloadUpdateChecker.cancelActiveJob(context)
            }
            .show()
    }

    private fun startUpdateCheck() {
        val context = context ?: return
        if (DownloadUpdateChecker.isRunning()) {
            showBackgroundCheckRunningDialog(context)
            return
        }
        if (mFilterJob?.isActive == true) return
        val appContext = context.applicationContext
        val targets = ArrayList<DownloadInfo>(getCurrentLabelList())
        if (targets.isEmpty()) {
            showTip(R.string.download_update_none, LENGTH_SHORT)
            return
        }
        val targetGids = targets.mapTo(HashSet()) { it.gid }
        val notifTitle = appContext.getString(R.string.download_filter_has_update)
        val inBackground = AtomicBoolean(false)
        val lastChecked = AtomicInteger(0)
        val lastTotal = AtomicInteger(targets.size)
        val lastFound = AtomicInteger(0)

        @SuppressLint("InflateParams")
        val dialogView = layoutInflater.inflate(R.layout.preference_dialog_check_update, null)
        val progressText = dialogView.findViewById<TextView>(R.id.progress_text)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.download_filter_has_update)
            .setView(dialogView)
            .setCancelable(false)
            .setPositiveButton(R.string.download_update_run_in_background) { d: DialogInterface, _: Int ->
                inBackground.set(true)
                d.dismiss()
                DownloadUpdateChecker.showProgressNotification(
                    appContext,
                    notifTitle,
                    lastChecked.get(),
                    lastTotal.get(),
                    lastFound.get(),
                )
                showTip(R.string.download_update_moved_to_background, LENGTH_SHORT)
            }
            .setNegativeButton(android.R.string.cancel) { _: DialogInterface?, _: Int ->
                DownloadUpdateChecker.cancelActiveJob(appContext)
            }
            .show()

        val job = DownloadUpdateChecker.backgroundScope.launch {
            var failed = 0
            var rateLimited = false
            var cancelled = false
            try {
                val result = DownloadUpdateChecker.check(
                    context = appContext,
                    infos = targets,
                    skipRecentlyChecked = true,
                ) { checked, total, found ->
                    lastChecked.set(checked)
                    lastTotal.set(total)
                    lastFound.set(found)
                    if (inBackground.get()) {
                        DownloadUpdateChecker.showProgressNotification(
                            appContext,
                            notifTitle,
                            checked,
                            total,
                            found,
                        )
                    } else {
                        withUIContext {
                            progressText.text = appContext.getString(
                                R.string.settings_download_check_update_progress,
                                checked,
                                total,
                                found,
                            )
                        }
                    }
                }
                failed = result.failed
                rateLimited = result.rateLimited
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                if (DownloadUpdateChecker.activeJob == currentCoroutineContext()[Job]) {
                    DownloadUpdateChecker.activeJob = null
                }
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                    val updatedOutdated = DownloadUpdateChecker.outdatedGids(appContext)
                    val found = updatedOutdated.count { it in targetGids }
                    val summaryMsg = when {
                        cancelled -> appContext.getString(R.string.settings_download_check_update_cancelled, found)
                        rateLimited -> appContext.getString(R.string.download_update_rate_limited, found)
                        found == 0 -> appContext.getString(R.string.download_update_none)
                        else -> appContext.getString(R.string.download_update_check_done, found, failed)
                    }
                    if (inBackground.get()) {
                        DownloadUpdateChecker.showCompletedNotification(appContext, notifTitle, summaryMsg)
                    } else {
                        DownloadUpdateChecker.cancelNotification(appContext)
                    }
                    if (isAdded) {
                        mOutdatedGids = updatedOutdated
                        if (!inBackground.get()) {
                            showTip(summaryMsg, LENGTH_LONG)
                            applyFilterType(TYPE_HAS_UPDATE)
                        } else {
                            mAdapter?.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
        DownloadUpdateChecker.activeJob = job
    }

    private fun startDuplicateTitleFilter() {
        val context = context ?: return
        if (mFilterJob?.isActive == true) return
        val targets = ArrayList<DownloadInfo>(getCurrentLabelList())

        @SuppressLint("InflateParams")
        val dialogView = layoutInflater.inflate(R.layout.preference_dialog_check_update, null)
        dialogView.findViewById<TextView>(R.id.progress_text).setText(R.string.download_duplicate_searching)
        val dialog = AlertDialog.Builder(context)
            .setView(dialogView)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _: DialogInterface?, _: Int -> mFilterJob?.cancel() }
            .show()
        mFilterJob = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val result = DuplicateTitleFinder.find(targets)
                withUIContext {
                    if (!isAdded) return@withUIContext
                    if (result.groupCount == 0) {
                        showTip(R.string.download_duplicate_none, LENGTH_SHORT)
                    } else {
                        mDuplicateGroups = result.groupOf
                        applyFilterType(TYPE_DUPLICATE)
                        showTip(
                            getString(R.string.download_duplicate_found, result.groupOf.size, result.groupCount),
                            LENGTH_SHORT,
                        )
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
            }
        }
    }

    private fun startUpgradeSelected(targets: List<DownloadInfo>) {
        val context = context ?: return
        if (DownloadUpdateChecker.isRunning()) {
            showBackgroundCheckRunningDialog(context)
            return
        }
        if (mFilterJob?.isActive == true || targets.isEmpty()) return
        val appContext = context.applicationContext
        val list = ArrayList(targets)
        val notifTitle = appContext.getString(R.string.download_upgrade_selected)
        val inBackground = AtomicBoolean(false)
        val lastChecked = AtomicInteger(0)
        val lastTotal = AtomicInteger(list.size)
        val lastFound = AtomicInteger(0)

        @SuppressLint("InflateParams")
        val dialogView = layoutInflater.inflate(R.layout.preference_dialog_check_update, null)
        val progressText = dialogView.findViewById<TextView>(R.id.progress_text)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.download_upgrade_selected)
            .setView(dialogView)
            .setCancelable(false)
            .setPositiveButton(R.string.download_update_run_in_background) { d: DialogInterface, _: Int ->
                inBackground.set(true)
                d.dismiss()
                DownloadUpdateChecker.showProgressNotification(
                    appContext,
                    notifTitle,
                    lastChecked.get(),
                    lastTotal.get(),
                    lastFound.get(),
                )
                showTip(R.string.download_update_moved_to_background, LENGTH_SHORT)
            }
            .setNegativeButton(android.R.string.cancel) { _: DialogInterface?, _: Int ->
                DownloadUpdateChecker.cancelActiveJob(appContext)
            }
            .show()

        val job = DownloadUpdateChecker.backgroundScope.launch {
            val updatedCount = AtomicInteger(0)
            val failedCount = AtomicInteger(0)
            val foundCount = AtomicInteger(0)
            val processedOldGids = ConcurrentHashMap.newKeySet<Long>()
            var cancelled = false
            var rateLimited = false
            try {
                val checkResult = DownloadUpdateChecker.check(
                    context = appContext,
                    infos = list,
                    skipRecentlyChecked = false,
                    onFoundUpdate = { oldGid, latestGid, latestToken ->
                        if (latestGid != oldGid && processedOldGids.add(oldGid)) {
                            when (
                                val result = GalleryUpgradeHelper.upgradeGallery(
                                    appContext,
                                    oldGid,
                                    latestGid,
                                    latestToken,
                                )
                            ) {
                                is GalleryUpgradeHelper.UpgradeResult.Success,
                                is GalleryUpgradeHelper.UpgradeResult.Merged,
                                -> {
                                    updatedCount.incrementAndGet()
                                }

                                is GalleryUpgradeHelper.UpgradeResult.ForegroundServiceNotAllowed -> {
                                    withUIContext {
                                        DownloadManager.startDownload(
                                            result.galleryDetail,
                                            result.label,
                                            result.time,
                                            oldGid,
                                        )
                                    }
                                    updatedCount.incrementAndGet()
                                }

                                is GalleryUpgradeHelper.UpgradeResult.Failed -> {
                                    processedOldGids.remove(oldGid)
                                    failedCount.incrementAndGet()
                                }
                            }
                        }
                    },
                    onProgress = { checked, totalCount, found ->
                        lastChecked.set(checked)
                        lastTotal.set(totalCount)
                        lastFound.set(found)
                        foundCount.set(found)
                        if (inBackground.get()) {
                            DownloadUpdateChecker.showProgressNotification(
                                appContext,
                                notifTitle,
                                checked,
                                totalCount,
                                found,
                            )
                        } else {
                            withUIContext {
                                progressText.text = appContext.getString(
                                    R.string.settings_download_check_update_progress,
                                    checked,
                                    totalCount,
                                    found,
                                )
                            }
                        }
                    },
                )
                rateLimited = checkResult.rateLimited
                foundCount.set(checkResult.found)
                failedCount.addAndGet(checkResult.failed)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                if (DownloadUpdateChecker.activeJob == currentCoroutineContext()[Job]) {
                    DownloadUpdateChecker.activeJob = null
                }
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                    val updated = updatedCount.get()
                    val failed = failedCount.get()
                    val msg = when {
                        cancelled -> appContext.getString(R.string.settings_download_check_update_cancelled, updated)
                        rateLimited -> appContext.getString(R.string.download_update_rate_limited, foundCount.get())
                        updated > 0 -> appContext.getString(R.string.settings_download_check_update_found, updated)
                        failed > 0 -> appContext.getString(R.string.settings_download_check_update_done_with_errors, failed)
                        else -> appContext.getString(R.string.settings_download_check_update_none)
                    }
                    if (inBackground.get()) {
                        DownloadUpdateChecker.showCompletedNotification(appContext, notifTitle, msg)
                    } else {
                        DownloadUpdateChecker.cancelNotification(appContext)
                    }
                    if (isAdded) {
                        if (!inBackground.get()) {
                            showTip(msg, LENGTH_LONG)
                        }
                        if (mType == TYPE_HAS_UPDATE) {
                            mOutdatedGids = DownloadUpdateChecker.outdatedGids(appContext)
                            updateForLabel()
                            updateView()
                        } else if (inBackground.get()) {
                            mAdapter?.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
        DownloadUpdateChecker.activeJob = job
    }

    private fun updateTitle() {
        setTitle(
            getString(
                R.string.scene_download_title,
                if (mLabel != null) mLabel else getString(R.string.download_all),
            ),
        )
    }

    private fun onInit() {
        if (!handleArguments(arguments)) {
            mLabel = Settings.recentDownloadLabel
            updateForLabel()
        }
    }

    private fun onRestore(savedInstanceState: Bundle) {
        mLabel = savedInstanceState.getString(KEY_LABEL)
        updateForLabel()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LABEL, mLabel)
    }

    override fun onCreateViewWithToolbar(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.scene_download, container, false)
        val content = ViewUtils.`$$`(view, R.id.content)
        mRecyclerView = ViewUtils.`$$`(content, R.id.recycler_view) as EasyRecyclerView
        mFastScroller = ViewUtils.`$$`(content, R.id.fast_scroller) as FastScroller
        mFabLayout = ViewUtils.`$$`(view, R.id.fab_layout) as FabLayout
        mTip = ViewUtils.`$$`(view, R.id.tip) as TextView
        mViewTransition = ViewTransition(content, mTip)
        val context = context
        val resources = context!!.resources
        val drawable = ContextCompat.getDrawable(requireContext(), R.drawable.big_download)
        drawable!!.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
        mTip!!.setCompoundDrawables(null, drawable, null, null)
        mAdapter = DownloadAdapter()
        mAdapter!!.setHasStableIds(true)
        mRecyclerView!!.adapter = mAdapter
        mLayoutManager = AutoStaggeredGridLayoutManager(0, StaggeredGridLayoutManager.VERTICAL)
        mLayoutManager!!.setColumnSize(Settings.detailSize)
        mLayoutManager!!.setStrategy(AutoStaggeredGridLayoutManager.STRATEGY_MIN_SIZE)
        mRecyclerView!!.layoutManager = mLayoutManager
        mRecyclerView!!.clipToPadding = false
        mRecyclerView!!.clipChildren = false
        mRecyclerView!!.setChoiceMode(EasyRecyclerView.CHOICE_MODE_MULTIPLE_CUSTOM)
        mRecyclerView!!.setCustomCheckedListener(DownloadChoiceListener())
        // Cancel change animation
        val itemAnimator = mRecyclerView!!.itemAnimator
        if (itemAnimator is SimpleItemAnimator) {
            itemAnimator.supportsChangeAnimations = false
        }
        val interval = resources.getDimensionPixelOffset(R.dimen.gallery_list_interval)
        val paddingH = resources.getDimensionPixelOffset(R.dimen.gallery_list_margin_h)
        val paddingV = resources.getDimensionPixelOffset(R.dimen.gallery_list_margin_v)
        val decoration = MarginItemDecoration(interval, paddingH, paddingV, paddingH, paddingV)
        mRecyclerView!!.addItemDecoration(decoration)
        if (mInitPosition >= 0) {
            mRecyclerView!!.scrollToPosition(mInitPosition)
            mInitPosition = -1
        }
        mItemTouchHelper = ItemTouchHelper(DownloadItemTouchHelperCallback())
        mItemTouchHelper!!.attachToRecyclerView(mRecyclerView)
        mFastScroller!!.attachToRecyclerView(mRecyclerView)
        val handlerDrawable = HandlerDrawable()
        handlerDrawable.setColor(theme.resolveColor(R.attr.widgetColorThemeAccent))
        mFastScroller!!.setHandlerDrawable(handlerDrawable)
        mFastScroller!!.setOnDragHandlerListener(this)
        mRecyclerView!!.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        if (mIsFastScrolling) {
                            mIsFastScrolling = false
                            refreshVisibleItemsAfterScroll()
                        }
                    }
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        // Normal finger drag is slow enough to render unless FastScroller is active
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val absDy = kotlin.math.abs(dy)
                if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING && absDy > 450) {
                    mIsFastScrolling = true
                } else if (mIsFastScrolling && absDy < 40 && recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
                    mIsFastScrolling = false
                    refreshVisibleItemsAfterScroll()
                }
            }
        })
        mFabLayout!!.setExpanded(expanded = false, animation = false)
        mFabLayout!!.setHidePrimaryFab(true)
        mFabLayout!!.setAutoCancel(false)
        mFabLayout!!.setOnClickFabListener(this)
        mFabLayout!!.getSecondaryFabAt(0)?.let {
            TooltipCompat.setTooltipText(it, getString(R.string.download_upgrade_selected))
        }
        mFabLayout!!.getSecondaryFabAt(2)?.let {
            TooltipCompat.setTooltipText(it, getString(R.string.download_check_above))
        }
        addAboveSnackView(mFabLayout!!)
        updateView()
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        updateTitle()
        setNavigationIcon(R.drawable.ic_baseline_menu_24)
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onResume() {
        super.onResume()
        if (mPageProgressCache.isNotEmpty()) {
            mPageProgressCache.clear()
            mAdapter?.notifyDataSetChanged()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mFilterJob?.cancel()
        mFilterJob = null
        mFetchPagesJob?.cancel()
        mFetchPagesJob = null
        mSortJob?.cancel()
        mSortJob = null
        if (null != mRecyclerView) {
            mRecyclerView!!.stopScroll()
            mRecyclerView = null
        }
        if (null != mFabLayout) {
            removeAboveSnackView(mFabLayout!!)
            mFabLayout = null
        }
        mRecyclerView = null
        mViewTransition = null
        mAdapter = null
        mLayoutManager = null
    }

    override fun onNavigationClick() {
        toggleDrawer(GravityCompat.START)
    }

    override fun getMenuResId(): Int = R.menu.scene_download

    override fun onMenuItemClick(item: MenuItem): Boolean {
        // Skip when in choice mode
        val activity: Activity? = mainActivity
        if (null == activity || null == mRecyclerView || mRecyclerView!!.isInCustomChoice) {
            return false
        }
        when (item.itemId) {
            R.id.action_filter -> {
                AlertDialog.Builder(requireActivity())
                    .setSingleChoiceItems(
                        R.array.download_state,
                        mType + 1,
                    ) { dialog: DialogInterface, which: Int ->
                        dialog.dismiss()
                        when (which) {
                            6 -> showFilterTitleDialog()
                            7 -> showHasUpdateFilterDialog()
                            8 -> startDuplicateTitleFilter()
                            else -> applyFilterType(which - 1)
                        }
                    }
                    .show()
                return true
            }

            R.id.action_start_all -> {
                val list = mList
                if (list != null) {
                    val gidList = LongList()
                    for (i in 0 until list.size) {
                        val info = list[i]
                        if (info.state == DownloadInfo.STATE_NONE || info.state == DownloadInfo.STATE_FAILED) {
                            gidList.add(info.gid)
                        }
                    }
                    if (gidList.size == 0) return true
                    DownloadManager.setPendingStartAllGids(gidList)
                }
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START_ALL
                ContextCompat.startForegroundService(activity, intent)
                return true
            }

            R.id.action_stop_all -> {
                // DownloadManager Actions
                DownloadManager.stopAllDownload()
                return true
            }

            R.id.action_open_download_labels -> {
                openDrawer(GravityCompat.END)
                return true
            }

            R.id.action_reset_reading_progress -> {
                AlertDialog.Builder(requireContext())
                    .setMessage(R.string.reset_reading_progress_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int ->
                        lifecycleScope.launchNonCancellable {
                            // DownloadManager Actions
                            DownloadManager.resetAllReadingProgress()
                            withUIContext {
                                mPageProgressCache.clear()
                                mAdapter?.notifyDataSetChanged()
                            }
                        }
                    }.show()
                return true
            }

            R.id.action_start_all_reversed -> {
                val list = mList ?: return true
                val gidList = LongList()
                for (i in list.size - 1 downTo 0) {
                    val info = list[i]
                    if (info.state == DownloadInfo.STATE_NONE || info.state == DownloadInfo.STATE_FAILED) {
                        gidList.add(info.gid)
                    }
                }
                if (gidList.size == 0) return true
                DownloadManager.setPendingStartAllGids(gidList)
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START_ALL
                ContextCompat.startForegroundService(activity, intent)
                return true
            }

            R.id.action_sort -> {
                AlertDialog.Builder(requireActivity())
                    .setSingleChoiceItems(
                        R.array.download_sort,
                        mSort,
                    ) { dialog: DialogInterface, which: Int ->
                        mSort = which
                        Settings.putDefaultSortingMethod(which)
                        dialog.dismiss()
                        updateForLabel()
                        updateView()
                    }
                    .show()
                return true
            }

            else -> return false
        }
    }

    private fun showFilterTitleDialog() {
        val activity = requireActivity()
        val allDownloads = ArrayList<DownloadInfo>(DownloadManager.allDownloadInfoList)
        val totalCount = allDownloads.size
        val cachedCount = DownloadTagStore.getCachedCount(allDownloads)
        val syncing = DownloadTagStore.isSyncing()

        val builder = EditTextDialogBuilder(
            activity,
            mKeyword,
            getString(R.string.download_filter_title_and_tag),
        )
        builder.setTitle(R.string.search)
        builder.setPositiveButton(android.R.string.ok, null)
        if (syncing) {
            val (done, total) = DownloadTagStore.getSyncProgress()
            builder.setNeutralButton(getString(R.string.download_tag_sync_stop, done, total)) { _, _ ->
                DownloadTagStore.cancelSync(activity)
                showTip(R.string.download_tag_sync_cancelled, LENGTH_SHORT)
            }
        } else if (cachedCount < totalCount) {
            builder.setNeutralButton(getString(R.string.download_tag_sync_button, cachedCount, totalCount)) { _, _ ->
                val started = DownloadTagStore.startBackgroundSync(activity, allDownloads)
                if (started) {
                    showTip(R.string.download_tag_sync_started, LENGTH_LONG)
                } else {
                    showTip(R.string.download_tag_sync_all_cached, LENGTH_SHORT)
                }
            }
        }
        val dialog = builder.show()
        val button: View? = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button?.setOnClickListener {
            val text = builder.text.trim { it <= ' ' }
            if (TextUtils.isEmpty(text)) {
                builder.setError(getString(R.string.text_is_empty))
            } else {
                builder.setError(null)
                dialog.dismiss()
                mType = TYPE_KEYWORD
                mKeyword = text
                updateForLabel()
                updateView()
            }
        }
    }

    fun updateView() {
        if (mList.isNullOrEmpty()) {
            mViewTransition?.showView(1)
        } else {
            mViewTransition?.showView(0)
        }
    }

    override fun onCreateDrawerView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.drawer_list_rv, container, false)
        val toolbar = view.findViewById<Toolbar>(R.id.toolbar)
        toolbar.setTitle(R.string.download_labels)
        toolbar.inflateMenu(R.menu.drawer_download)
        toolbar.setOnMenuItemClickListener { item: MenuItem ->
            val id = item.itemId
            if (id == R.id.action_add) {
                val builder =
                    EditTextDialogBuilder(requireContext(), null, getString(R.string.download_labels))
                builder.setTitle(R.string.new_label_title)
                builder.setPositiveButton(android.R.string.ok, null)
                val dialog = builder.show()
                NewLabelDialogHelper(builder, dialog)
                return@setOnMenuItemClickListener true
            } else if (id == R.id.action_default_download_label) {
                val list = DownloadManager.labelList
                val items = arrayOfNulls<String>(list.size + 2)
                items[0] = getString(R.string.let_me_select)
                items[1] = getString(R.string.default_download_label_name)
                var i = 0
                val n = list.size
                while (i < n) {
                    items[i + 2] = list[i].label
                    i++
                }
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.default_download_label)
                    .setItems(items) { _: DialogInterface?, which: Int ->
                        if (which == 0) {
                            Settings.putHasDefaultDownloadLabel(false)
                        } else {
                            Settings.putHasDefaultDownloadLabel(true)
                            val label: String? = if (which == 1) {
                                null
                            } else {
                                items[which]
                            }
                            Settings.putDefaultDownloadLabel(label)
                        }
                    }.show()
                return@setOnMenuItemClickListener true
            }
            false
        }
        initLabels()
        mLabelAdapter = DownloadLabelAdapter(inflater)
        val recyclerView = view.findViewById<EasyRecyclerView>(R.id.recycler_view_drawer)
        recyclerView.layoutManager = LinearLayoutManager(context)
        val decoration = LinearDividerItemDecoration(
            LinearDividerItemDecoration.VERTICAL,
            theme.resolveColor(R.attr.dividerColor),
            LayoutUtils.dp2pix(context, 1f),
        )
        decoration.setShowLastDivider(true)
        mLabelAdapter!!.setHasStableIds(true)
        mLabelItemTouchHelper = ItemTouchHelper(DownloadLabelItemTouchHelperCallback())
        mLabelItemTouchHelper!!.attachToRecyclerView(recyclerView)
        recyclerView.adapter = mLabelAdapter
        return view
    }

    override fun onBackPressed() {
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice) {
            mRecyclerView!!.outOfCustomChoiceMode()
        } else {
            super.onBackPressed()
        }
    }

    private fun refreshVisibleItemsAfterScroll() {
        val rv = mRecyclerView ?: return
        val list = mList ?: return
        val count = rv.childCount
        for (i in 0 until count) {
            val child = rv.getChildAt(i) ?: continue
            val holder = rv.getChildViewHolder(child) as? DownloadHolder ?: continue
            val pos = holder.bindingAdapterPosition
            if (pos in 0 until list.size) {
                val info = list[pos]
                if (holder.thumb.tag != info.gid) {
                    info.thumb?.let {
                        holder.thumb.tag = info.gid
                        holder.thumb.load(
                            getThumbKey(info.gid),
                            encodeMagicRequest(info),
                            crossfade = false,
                            hardware = false,
                        )
                    }
                }
                if (info.state != DownloadInfo.STATE_DOWNLOAD && holder.pages.visibility != View.VISIBLE) {
                    bindPageProgress(holder, info)
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun updateVisiblePageProgress() {
        val rv = mRecyclerView ?: return
        val list = mList ?: return
        val count = rv.childCount
        for (i in 0 until count) {
            val child = rv.getChildAt(i) ?: continue
            val holder = rv.getChildViewHolder(child) as? DownloadHolder ?: continue
            val pos = holder.bindingAdapterPosition
            if (pos in 0 until list.size) {
                val info = list[pos]
                if (info.state != DownloadInfo.STATE_DOWNLOAD && holder.pages.tag == info.gid) {
                    val cached = mPageProgressCache[info.gid]
                    if (cached != null && cached.second > 0) {
                        holder.pages.text = "${cached.first}/${cached.second}"
                        holder.pages.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    override fun onStartDragHandler() {
        mIsFastScrolling = true
        // Lock right drawer
        setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.END)
    }

    override fun onEndDragHandler() {
        if (mIsFastScrolling) {
            mIsFastScrolling = false
            refreshVisibleItemsAfterScroll()
        }
        // Restore right drawer
        if (null != mRecyclerView && !mRecyclerView!!.isInCustomChoice) {
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END)
        }
    }

    override fun onClickPrimaryFab(view: FabLayout, fab: FloatingActionButton) {
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice) {
            mRecyclerView!!.outOfCustomChoiceMode()
        }
    }

    override fun onClickSecondaryFab(view: FabLayout, fab: FloatingActionButton, position: Int) {
        val context = context
        val activity = mainActivity
        val recyclerView = mRecyclerView
        if (null == context || null == activity || null == recyclerView) {
            return
        }
        if (1 == position) {
            recyclerView.checkAll()
        } else if (2 == position) {
            var maxCheckedPosition = -1
            recyclerView.checkedItemPositions?.let {
                for (i in 0 until it.size) {
                    if (it.valueAt(i)) {
                        val pos = it.keyAt(i)
                        if (pos > maxCheckedPosition) {
                            maxCheckedPosition = pos
                        }
                    }
                }
            }
            if (maxCheckedPosition >= 0) {
                recyclerView.checkRange(0, maxCheckedPosition)
            }
        } else {
            val list = mList ?: return
            var gidList: LongList? = null
            var downloadInfoList: MutableList<DownloadInfo>? = null
            val collectGid = position == 3 || position == 4 || position == 5 // Start, Stop, Delete
            val collectDownloadInfo = position == 0 || position == 5 || position == 6 // Upgrade, Delete, Move
            if (collectGid) {
                gidList = LongList()
            }
            if (collectDownloadInfo) {
                downloadInfoList = LinkedList()
            }
            recyclerView.checkedItemPositions?.let {
                for (i in 0 until it.size) {
                    if (it.valueAt(i)) {
                        val info = list[it.keyAt(i)]
                        if (collectDownloadInfo) {
                            downloadInfoList!!.add(info)
                        }
                        if (collectGid) {
                            gidList!!.add(info.gid)
                        }
                    }
                }
            }
            when (position) {
                // Upgrade selected to latest version
                0 -> {
                    recyclerView.outOfCustomChoiceMode()
                    startUpgradeSelected(downloadInfoList!!)
                }

                // Start
                3 -> {
                    val intent = Intent(activity, DownloadService::class.java)
                    intent.action = DownloadService.ACTION_START_RANGE
                    intent.putExtra(DownloadService.KEY_GID_LIST, gidList)
                    ContextCompat.startForegroundService(activity, intent)
                    // Cancel check mode
                    recyclerView.outOfCustomChoiceMode()
                }

                // Stop
                4 -> {
                    // DownloadManager Actions
                    DownloadManager.stopRangeDownload(gidList!!)
                    // Cancel check mode
                    recyclerView.outOfCustomChoiceMode()
                }

                // Delete
                5 -> {
                    val builder = CheckBoxDialogBuilder(
                        context,
                        getString(R.string.download_remove_dialog_message_2, gidList!!.size),
                        getString(R.string.download_remove_dialog_check_text),
                        Settings.removeImageFiles,
                    )
                    val helper = DeleteRangeDialogHelper(
                        downloadInfoList!!,
                        gidList,
                        builder,
                    )
                    builder.setTitle(R.string.download_remove_dialog_title)
                        .setPositiveButton(android.R.string.ok, helper)
                        .show()
                }

                // Move
                6 -> {
                    val labelRawList = DownloadManager.labelList
                    val labelList: MutableList<String> = ArrayList(labelRawList.size + 1)
                    labelList.add(getString(R.string.default_download_label_name))
                    labelRawList.forEach {
                        labelList.add(it.label!!)
                    }
                    val labels = labelList.toTypedArray()
                    val helper = MoveDialogHelper(labels, downloadInfoList!!)
                    AlertDialog.Builder(context)
                        .setTitle(R.string.download_move_dialog_title)
                        .setItems(labels, helper)
                        .show()
                }
            }
        }
    }

    private fun compareDownloadInfo(o1: DownloadInfo, o2: DownloadInfo): Int {
        val title1 = EhUtils.getSuitableTitle(o1)
        val title2 = EhUtils.getSuitableTitle(o2)
        return when (mSort) {
            0 -> o2.time.compareTo(o1.time)
            1 -> o1.time.compareTo(o2.time)
            2 -> title1.compareTo(title2, true)
            3 -> title2.compareTo(title1, true)
            4 -> getAuthor(title1).compareTo(getAuthor(title2), true)
            5 -> getAuthor(title2).compareTo(getAuthor(title1), true)
            6 -> getName(title1).compareTo(getName(title2), true)
            7 -> getName(title2).compareTo(getName(title1), true)
            8 -> o1.category.compareTo(o2.category)
            9 -> o2.category.compareTo(o1.category)
            else -> 0
        }
    }

    private fun matchesCurrentLabel(info: DownloadInfo): Boolean = when (mLabel) {
        null -> true
        getString(R.string.default_download_label_name) -> info.label == null
        else -> mLabel == info.label
    }

    private fun findInsertIndex(targetList: List<DownloadInfo>, info: DownloadInfo): Int {
        if (targetList.isEmpty()) return 0
        return when (mSort) {
            0 -> {
                if (info.time >= targetList[0].time) {
                    0
                } else {
                    val idx = targetList.indexOfFirst { info.time >= it.time }
                    if (idx >= 0) idx else targetList.size
                }
            }
            1 -> {
                if (info.time >= targetList.last().time) {
                    targetList.size
                } else {
                    val idx = targetList.indexOfFirst { info.time < it.time }
                    if (idx >= 0) idx else targetList.size
                }
            }
            10 -> targetList.size
            else -> {
                val idx = targetList.indexOfFirst { compareDownloadInfo(info, it) < 0 }
                if (idx >= 0) idx else targetList.size
            }
        }
    }

    override fun onAdd(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        val currentList = mList ?: return
        if (!matchesCurrentLabel(info)) {
            return
        }
        if (mType != -1 && !matchFilter(info)) {
            return
        }
        if (mSort == SORT_TITLE_SIMILARITY || mType == TYPE_DUPLICATE) {
            updateForLabel()
            updateView()
            return
        }
        if (currentList.contains(info)) {
            return
        }
        val insertPos = findInsertIndex(currentList, info)
        currentList.add(insertPos, info)
        mAdapter?.notifyItemInserted(insertPos)
        updateTitle()
        updateView()
    }

    override fun onUpdate(info: DownloadInfo, list: List<DownloadInfo>) {
        if (null == mList) {
            return
        }
        val index = mList!!.indexOf(info)
        if (index >= 0) {
            mAdapter?.notifyItemChanged(index, PAYLOAD_STATE)
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onUpdateAll() {
        mAdapter?.notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onReload() {
        if (mRecyclerView?.isInCustomChoice != true) {
            updateForLabel()
        } else {
            mAdapter?.notifyDataSetChanged()
        }
        mLabelAdapter?.notifyDataSetChanged()
        updateView()
    }

    override fun onChange() {
        lifecycleScope.launchUI {
            mLabel = null
            updateForLabel()
            updateView()
        }
    }

    override fun onRenameLabel(from: String, to: String) {
        if (!ObjectUtils.equal(mLabel, from)) {
            return
        }
        mLabel = to
        updateForLabel()
        updateView()
    }

    override fun onRemove(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
        val currentList = mList ?: return
        val index = currentList.indexOf(info)
        if (index < 0) {
            return
        }
        currentList.removeAt(index)
        mAdapter?.notifyItemRemoved(index)
        updateTitle()
        updateView()
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onUpdateLabels() {
        lifecycleScope.launchUI {
            initLabels()
            mLabelAdapter?.notifyDataSetChanged()
            updateForLabel()
            updateView()
        }
    }

    private fun bindForState(holder: DownloadHolder, info: DownloadInfo) {
        val context = context ?: return
        when (info.state) {
            DownloadInfo.STATE_NONE -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_none),
            )

            DownloadInfo.STATE_WAIT -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_wait),
            )

            DownloadInfo.STATE_DOWNLOAD -> bindProgress(holder, info)

            DownloadInfo.STATE_FAILED -> {
                val text: String = if (info.legacy <= 0) {
                    context.getString(R.string.download_state_failed)
                } else {
                    context.getString(R.string.download_state_failed_2, info.legacy)
                }
                bindState(holder, info, text)
            }

            DownloadInfo.STATE_FINISH -> bindState(
                holder,
                info,
                context.getString(R.string.download_state_finish),
            )
        }
    }

    private fun bindState(holder: DownloadHolder, info: DownloadInfo, state: String) {
        holder.uploader.visibility = View.VISIBLE
        holder.rating.visibility = View.VISIBLE
        holder.category.visibility = View.VISIBLE
        holder.state.visibility = View.VISIBLE
        holder.progressBar.visibility = View.GONE
        holder.percent.visibility = View.GONE
        holder.speed.visibility = View.GONE
        if (info.state == DownloadInfo.STATE_WAIT || info.state == DownloadInfo.STATE_DOWNLOAD) {
            holder.start.visibility = View.GONE
            holder.stop.visibility = View.VISIBLE
        } else {
            holder.start.visibility = View.VISIBLE
            holder.stop.visibility = View.GONE
        }
        holder.state.text = state
        if (mSort == 0 && mType == -1) {
            holder.move.visibility = View.VISIBLE
        } else {
            holder.move.visibility = View.GONE
        }
        bindPageProgress(holder, info)
    }

    @SuppressLint("SetTextI18n")
    private fun bindPageProgress(holder: DownloadHolder, info: DownloadInfo) {
        val gid = info.gid
        holder.pages.tag = gid
        val cached = mPageProgressCache[gid]
        if (cached != null) {
            val (readPage, totalPages) = cached
            if (totalPages > 0) {
                holder.pages.text = "$readPage/$totalPages"
                holder.pages.visibility = View.VISIBLE
            } else {
                holder.pages.visibility = View.GONE
            }
            return
        }
        holder.pages.visibility = View.GONE
        if (mIsFastScrolling) return
        val appContext = context?.applicationContext ?: return
        lifecycleScope.launch(mPageProgressDispatcher) {
            if (holder.pages.tag != gid || mIsFastScrolling) return@launch
            val spiderInfo = if (info.state == DownloadInfo.STATE_NONE) {
                readFromCache(gid)
            } else {
                SpiderDen.getGalleryDownloadDir(gid)
                    ?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
                    ?.let { readFromUniFile(it) }
                    ?: readFromCache(gid)
            }
            val pagesPrefs = appContext.getSharedPreferences(PREF_DOWNLOAD_PAGES, Context.MODE_PRIVATE)
            val savedPages = pagesPrefs.getInt(gid.toString(), 0)
            val totalPages = when {
                spiderInfo != null && spiderInfo.pages > 0 -> spiderInfo.pages
                info.pages > 0 -> info.pages
                savedPages > 0 -> savedPages
                else -> 0
            }
            if (totalPages > 0 && savedPages != totalPages) {
                pagesPrefs.edit().putInt(gid.toString(), totalPages).apply()
            }
            val startPage = spiderInfo?.startPage ?: 0
            val readPage = if (totalPages > 0 && startPage > 0) {
                (startPage + 1).coerceAtMost(totalPages)
            } else {
                0
            }
            if (totalPages > 0) {
                mPageProgressCache[gid] = readPage to totalPages
            } else {
                // Undownloaded gallery without local SpiderInfo: batch-fetch page count via gdata API
                val token = info.token
                if (!token.isNullOrEmpty() && mAttemptedPageFetch.add(gid)) {
                    mPendingPageFetch[gid] = token
                    scheduleFetchMissingPages(appContext)
                }
            }
            withUIContext {
                if (isAdded && holder.pages.tag == gid && info.state != DownloadInfo.STATE_DOWNLOAD) {
                    if (totalPages > 0) {
                        holder.pages.text = "$readPage/$totalPages"
                        holder.pages.visibility = View.VISIBLE
                    } else {
                        holder.pages.visibility = View.GONE
                    }
                }
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun scheduleFetchMissingPages(appContext: Context) {
        if (mFetchPagesJob?.isActive == true) return
        mFetchPagesJob = lifecycleScope.launchIO {
            // Brief coalesce so visible items are fetched together in one gdata batch (up to 25)
            kotlinx.coroutines.delay(250L)
            val pagesPrefs = appContext.getSharedPreferences(PREF_DOWNLOAD_PAGES, Context.MODE_PRIVATE)
            while (mPendingPageFetch.isNotEmpty()) {
                while (mIsFastScrolling) {
                    kotlinx.coroutines.delay(150L)
                }
                val batch = ArrayList<BaseGalleryInfo>(25)
                val iterator = mPendingPageFetch.entries.iterator()
                while (iterator.hasNext() && batch.size < 25) {
                    val (gid, token) = iterator.next()
                    iterator.remove()
                    batch.add(
                        BaseGalleryInfo().apply {
                            this.gid = gid
                            this.token = token
                        },
                    )
                }
                if (batch.isEmpty()) break
                val fetched = runSuspendCatching {
                    EhEngine.fillGalleryListByApi(batch, EhUrl.referer)
                }.isSuccess
                if (!fetched) {
                    // Stop immediately on error or rate-limit to avoid hammering E-Hentai API
                    mPendingPageFetch.clear()
                    break
                }
                val editor = pagesPrefs.edit()
                var updated = false
                for (gi in batch) {
                    if (gi.pages > 0) {
                        editor.putInt(gi.gid.toString(), gi.pages)
                        mPageProgressCache[gi.gid] = 0 to gi.pages
                        updated = true
                    }
                }
                editor.apply()
                if (updated) {
                    withUIContext {
                        if (isAdded) {
                            updateVisiblePageProgress()
                        }
                    }
                }
                if (mPendingPageFetch.isNotEmpty()) {
                    kotlinx.coroutines.delay(PAGE_FETCH_BATCH_INTERVAL_MS)
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun bindProgress(holder: DownloadHolder, info: DownloadInfo) {
        holder.uploader.visibility = View.GONE
        holder.rating.visibility = View.GONE
        holder.category.visibility = View.GONE
        holder.pages.visibility = View.GONE
        holder.state.visibility = View.GONE
        holder.progressBar.visibility = View.VISIBLE
        holder.percent.visibility = View.VISIBLE
        holder.speed.visibility = View.VISIBLE
        if (info.state == DownloadInfo.STATE_WAIT || info.state == DownloadInfo.STATE_DOWNLOAD) {
            holder.start.visibility = View.GONE
            holder.stop.visibility = View.VISIBLE
        } else {
            holder.start.visibility = View.VISIBLE
            holder.stop.visibility = View.GONE
        }
        if (info.total <= 0 || info.finished < 0) {
            holder.percent.text = null
            holder.progressBar.isIndeterminate = true
        } else {
            holder.percent.text = info.finished.toString() + "/" + info.total
            holder.progressBar.isIndeterminate = false
            holder.progressBar.max = info.total
            holder.progressBar.progress = info.finished
        }
        var speed = info.speed
        if (speed < 0) {
            speed = 0
        }
        holder.speed.text = FileUtils.humanReadableByteCount(speed, false) + "/S"
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class DownloadLabelHolder(
        itemView: View,
    ) : RecyclerView.ViewHolder(itemView),
        View.OnTouchListener {
        val label: TextView = ViewUtils.`$$`(itemView, R.id.tv_key) as TextView
        val option: ImageView = ViewUtils.`$$`(itemView, R.id.iv_option) as ImageView

        init {
            option.setOnTouchListener(this)
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (mLabelItemTouchHelper != null && event.action == MotionEvent.ACTION_DOWN) {
                mLabelItemTouchHelper!!.startDrag(this)
            }
            return false
        }
    }

    private inner class DownloadLabelAdapter(private val mInflater: LayoutInflater) : RecyclerView.Adapter<DownloadLabelHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadLabelHolder {
            val holder = DownloadLabelHolder(mInflater.inflate(R.layout.item_drawer_list, parent, false))
            holder.itemView.setOnClickListener {
                val index = holder.bindingAdapterPosition
                val label1: String? = if (index == 0) {
                    null
                } else {
                    mLabels[index]
                }
                if (!ObjectUtils.equal(label1, mLabel)) {
                    mLabel = label1
                    updateForLabel()
                    updateView()
                    closeDrawer(GravityCompat.END)
                }
            }
            holder.itemView.setOnLongClickListener {
                val index = holder.bindingAdapterPosition
                if (index >= LABEL_OFFSET) {
                    val popupMenu = PopupMenu(requireContext(), holder.option)
                    popupMenu.inflate(R.menu.download_label_option)
                    popupMenu.show()
                    popupMenu.setOnMenuItemClickListener(
                        object : PopupMenu.OnMenuItemClickListener {
                            override fun onMenuItemClick(item: MenuItem): Boolean {
                                val label = mLabels[index]
                                when (item.itemId) {
                                    R.id.menu_label_rename -> {
                                        val builder = EditTextDialogBuilder(
                                            requireContext(),
                                            label,
                                            getString(R.string.download_labels),
                                        )
                                        builder.setTitle(R.string.rename_label_title)
                                        builder.setPositiveButton(android.R.string.ok, null)
                                        val dialog = builder.show()
                                        RenameLabelDialogHelper(builder, dialog, label)
                                        return true
                                    }

                                    R.id.menu_label_remove -> {
                                        AlertDialog.Builder(requireContext())
                                            .setTitle(R.string.delete_label_title)
                                            .setMessage(getString(R.string.delete_label_message, label))
                                            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                                                // DownloadManager Actions
                                                DownloadManager.deleteLabel(label)
                                                mLabels.removeAt(index)
                                                notifyItemRemoved(index)
                                            }
                                            .setNegativeButton(android.R.string.cancel, null)
                                            .show()
                                        return true
                                    }
                                }
                                return false
                            }
                        },
                    )
                }
                return@setOnLongClickListener true
            }
            return holder
        }

        @SuppressLint("SetTextI18n")
        override fun onBindViewHolder(holder: DownloadLabelHolder, position: Int) {
            val index = holder.bindingAdapterPosition
            val label = mLabels[index]
            val list = when (position) {
                0 -> {
                    DownloadManager.allDownloadInfoList
                }

                1 -> {
                    DownloadManager.defaultDownloadInfoList
                }

                else -> {
                    DownloadManager.getLabelDownloadInfoList(label)
                }
            }
            if (list != null) {
                holder.label.text = label + " [" + list.size + "]"
            } else {
                holder.label.text = label
            }
            if (position < LABEL_OFFSET) {
                holder.option.visibility = View.GONE
            } else {
                holder.option.visibility = View.VISIBLE
            }
        }

        override fun getItemId(position: Int): Long = (if (position < LABEL_OFFSET) position else mLabels[position].hashCode()).toLong()

        override fun getItemCount(): Int = mLabels.size
    }

    private inner class DeleteRangeDialogHelper(
        private val mDownloadInfoList: List<DownloadInfo>,
        private val mGidList: LongList,
        private val mBuilder: CheckBoxDialogBuilder,
    ) : DialogInterface.OnClickListener {
        override fun onClick(dialog: DialogInterface, which: Int) {
            if (which != DialogInterface.BUTTON_POSITIVE) {
                return
            }

            // Cancel check mode
            if (mRecyclerView != null) {
                mRecyclerView!!.outOfCustomChoiceMode()
            }

            // Delete
            // DownloadManager Actions
            DownloadManager.deleteRangeDownload(mGidList)

            // Delete image files
            val checked = mBuilder.isChecked
            Settings.putRemoveImageFiles(checked)
            if (checked) {
                val files = arrayOfNulls<UniFile>(mDownloadInfoList.size)
                for ((i, info) in mDownloadInfoList.withIndex()) {
                    // Put file
                    files[i] = SpiderDen.getGalleryDownloadDir(info.gid)
                    // DB Actions
                    DownloadManager.removeDownloadDirname(info.gid)
                }
                // Other Actions
                lifecycleScope.launchIO {
                    runCatching {
                        files.forEach { it?.delete() }
                    }
                }
            }
        }
    }

    private inner class MoveDialogHelper(
        private val mLabels: Array<String>,
        private val mDownloadInfoList: List<DownloadInfo>,
    ) : DialogInterface.OnClickListener {
        @SuppressLint("NotifyDataSetChanged")
        override fun onClick(dialog: DialogInterface, which: Int) {
            // Cancel check mode
            context ?: return
            if (null != mRecyclerView) {
                mRecyclerView!!.outOfCustomChoiceMode()
            }
            val label: String? = if (which == 0) {
                null
            } else {
                mLabels[which]
            }
            // DownloadManager Actions
            DownloadManager.changeLabel(mDownloadInfoList, label)
            mLabelAdapter?.notifyDataSetChanged()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class DownloadHolder(itemView: View) :
        RecyclerView.ViewHolder(itemView),
        View.OnClickListener,
        View.OnTouchListener {
        val thumb: LoadImageView = itemView.findViewById(R.id.thumb)
        val title: TextView = itemView.findViewById(R.id.title)
        val uploader: TextView = itemView.findViewById(R.id.uploader)
        val rating: SimpleRatingView = itemView.findViewById(R.id.rating)
        val category: TextView = itemView.findViewById(R.id.category)
        val pages: TextView = itemView.findViewById(R.id.pages)
        val olderVersion: ImageView? = itemView.findViewById(R.id.older_version)
        val start: View = itemView.findViewById(R.id.start)
        val stop: View = itemView.findViewById(R.id.stop)
        val move: View = itemView.findViewById(R.id.move)
        val state: TextView = itemView.findViewById(R.id.state)
        val progressBar: ProgressBar = itemView.findViewById(R.id.progress_bar)
        val percent: TextView = itemView.findViewById(R.id.percent)
        val speed: TextView = itemView.findViewById(R.id.speed)

        init {
            // TODO cancel on click listener when select items
            thumb.setOnClickListener(this)
            start.setOnClickListener(this)
            stop.setOnClickListener(this)
            move.setOnTouchListener(this)
        }

        override fun onClick(v: View) {
            val context = context
            val activity: Activity? = mainActivity
            val recyclerView = mRecyclerView
            if (null == context || null == activity || null == recyclerView || recyclerView.isInCustomChoice) {
                return
            }
            val list = mList ?: return
            val size = list.size
            val index = recyclerView.getChildAdapterPosition(itemView)
            if (index < 0 || index >= size) {
                return
            }
            if (thumb === v) {
                val args = Bundle()
                args.putString(
                    GalleryDetailScene.KEY_ACTION,
                    GalleryDetailScene.ACTION_GALLERY_INFO,
                )
                args.putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, list[index])
                val announcer = Announcer(GalleryDetailScene::class.java).setArgs(args)
                announcer.setTranHelper(EnterGalleryDetailTransaction(thumb))
                startScene(announcer)
            } else if (start === v) {
                val intent = Intent(activity, DownloadService::class.java)
                intent.action = DownloadService.ACTION_START
                intent.putExtra(DownloadService.KEY_GALLERY_INFO, list[index])
                ContextCompat.startForegroundService(activity, intent)
            } else if (stop === v) {
                // DownloadManager Actions
                DownloadManager.stopDownload(list[index].gid)
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (mItemTouchHelper != null && event.action == MotionEvent.ACTION_DOWN) {
                mItemTouchHelper!!.startDrag(this)
            }
            return false
        }
    }

    private inner class DownloadAdapter : RecyclerView.Adapter<DownloadHolder>() {
        private val mInflater: LayoutInflater = layoutInflater
        private val mListThumbWidth: Int
        private val mListThumbHeight: Int

        init {
            @SuppressLint("InflateParams")
            val calculator =
                mInflater.inflate(R.layout.item_gallery_list_thumb_height, null)
            ViewUtils.measureView(calculator, 1024, ViewGroup.LayoutParams.WRAP_CONTENT)
            mListThumbHeight = calculator.measuredHeight
            mListThumbWidth = mListThumbHeight * 2 / 3
        }

        override fun getItemId(position: Int): Long = if (mList == null || position < 0 || position >= mList!!.size) {
            0
        } else {
            mList!![position].gid
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadHolder {
            val holder = DownloadHolder(mInflater.inflate(R.layout.item_download, parent, false))
            val lp = holder.thumb.layoutParams
            lp.width = mListThumbWidth
            lp.height = mListThumbHeight
            holder.thumb.layoutParams = lp
            return holder
        }

        override fun onBindViewHolder(holder: DownloadHolder, position: Int) {
            if (mList == null) {
                return
            }
            val info = mList!![holder.bindingAdapterPosition]
            if (holder.thumb.tag != info.gid) {
                holder.thumb.resetClip()
                holder.thumb.setImageDrawable(null)
                if (!mIsFastScrolling) {
                    info.thumb?.let {
                        holder.thumb.tag = info.gid
                        holder.thumb.load(
                            getThumbKey(info.gid),
                            encodeMagicRequest(info),
                            crossfade = false,
                            hardware = false,
                        )
                    } ?: run {
                        holder.thumb.tag = null
                    }
                } else {
                    holder.thumb.tag = null
                }
            }
            holder.title.text = EhUtils.getSuitableTitle(info)
            holder.uploader.text = info.uploader
            holder.rating.rating = info.rating
            val hasNewerVersion = context?.let { OlderVersionMatcher.hasNewerVersionAvailable(it, info.gid) } == true
            holder.olderVersion?.visibility = if (hasNewerVersion) View.VISIBLE else View.GONE
            val category = holder.category
            val newCategoryText = EhUtils.getCategory(info.category)
            if (!newCategoryText.contentEquals(category.text)) {
                category.text = newCategoryText
                category.setBackgroundColor(EhUtils.getCategoryColor(info.category))
            }
            bindForState(holder, info)

            // Update transition name
            ViewCompat.setTransitionName(
                holder.thumb,
                TransitionNameFactory.getThumbTransitionName(info.gid),
            )
            holder.itemView.setOnClickListener {
                if (mainActivity != null && mRecyclerView != null && mList != null) {
                    val index = holder.bindingAdapterPosition
                    if (mRecyclerView!!.isInCustomChoice) {
                        mRecyclerView!!.toggleItemChecked(index)
                    } else {
                       if (index in 0 until mList!!.size) {
                            val gidList = mList!!.map { it.gid }.toLongArray()
                            val intent = Intent(mainActivity!!, GalleryActivity::class.java)
                            intent.action = GalleryActivity.ACTION_EH
                            intent.putExtra(GalleryActivity.KEY_GALLERY_INFO, mList!![index])
                            intent.putExtra(GalleryActivity.KEY_FROM_DOWNLOAD, true)
                            intent.putExtra(GalleryActivity.KEY_DOWNLOAD_GID_LIST, gidList)
                            startActivity(intent)
                        }
                    }
                }
            }
            holder.itemView.setOnLongClickListener {
                if (mRecyclerView != null) {
                    if (!mRecyclerView!!.isInCustomChoice) {
                        mRecyclerView!!.intoCustomChoiceMode()
                    }
                    mRecyclerView!!.toggleItemChecked(holder.bindingAdapterPosition)
                    return@setOnLongClickListener true
                }
                return@setOnLongClickListener false
            }
        }

        override fun onBindViewHolder(
            holder: DownloadHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.any { it == PAYLOAD_STATE }) {
                mList?.let { bindForState(holder, it[position]) }
            } else {
                super.onBindViewHolder(holder, position, payloads)
            }
        }

        override fun getItemCount(): Int = if (mList == null) 0 else mList!!.size
    }

    private inner class DownloadChoiceListener : CustomChoiceListener {
        override fun onIntoCustomChoice(view: EasyRecyclerView) {
            if (mFabLayout != null) {
                mFabLayout!!.isExpanded = true
            }
            // Lock drawer
            setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
            setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.END)
        }

        override fun onOutOfCustomChoice(view: EasyRecyclerView) {
            if (mFabLayout != null) {
                mFabLayout!!.isExpanded = false
            }
            // Unlock drawer
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.END)
        }

        override fun onItemCheckedStateChanged(
            view: EasyRecyclerView,
            position: Int,
            id: Long,
            checked: Boolean,
        ) {
            if (view.checkedItemCount == 0) {
                view.outOfCustomChoiceMode()
            }
        }
    }

    private inner class RenameLabelDialogHelper(
        private val mBuilder: EditTextDialogBuilder,
        private val mDialog: AlertDialog,
        private val mOriginalLabel: String?,
    ) : View.OnClickListener {
        init {
            val button: Button = mDialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener(this)
        }

        @SuppressLint("NotifyDataSetChanged")
        override fun onClick(v: View) {
            context ?: return
            val text = mBuilder.text
            if (TextUtils.isEmpty(text)) {
                mBuilder.setError(getString(R.string.label_text_is_empty))
            } else if (getString(R.string.download_all) == text || getString(R.string.default_download_label_name) == text) {
                mBuilder.setError(getString(R.string.label_text_is_invalid))
            } else if (DownloadManager.containLabel(text)) {
                mBuilder.setError(getString(R.string.label_text_exist))
            } else {
                mBuilder.setError(null)
                mDialog.dismiss()
                // DownloadManager Actions
                DownloadManager.renameLabel(mOriginalLabel!!, text)
                if (mLabelAdapter != null) {
                    initLabels()
                    mLabelAdapter!!.notifyDataSetChanged()
                }
            }
        }
    }

    private inner class NewLabelDialogHelper(
        private val mBuilder: EditTextDialogBuilder,
        private val mDialog: AlertDialog,
    ) : View.OnClickListener {
        init {
            val button: Button = mDialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener(this)
        }

        override fun onClick(v: View) {
            context ?: return
            val text = mBuilder.text
            if (TextUtils.isEmpty(text)) {
                mBuilder.setError(getString(R.string.label_text_is_empty))
            } else if (getString(R.string.download_all) == text || getString(R.string.default_download_label_name) == text) {
                mBuilder.setError(getString(R.string.label_text_is_invalid))
            } else if (DownloadManager.containLabel(text)) {
                mBuilder.setError(getString(R.string.label_text_exist))
            } else {
                mBuilder.setError(null)
                mDialog.dismiss()
                // DownloadManager Actions
                DownloadManager.addLabel(text)
                initLabels()
                mLabelAdapter?.notifyItemInserted(mLabels.size - 1)
            }
        }
    }

    private inner class DownloadLabelItemTouchHelperCallback : ItemTouchHelper.Callback() {
        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ): Int {
            val position = viewHolder.bindingAdapterPosition
            return if (position < LABEL_OFFSET) {
                makeMovementFlags(0, 0)
            } else {
                makeMovementFlags(
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN,
                    0,
                )
            }
        }

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val fromPosition = viewHolder.bindingAdapterPosition
            val toPosition = target.bindingAdapterPosition
            if (fromPosition == toPosition || toPosition < LABEL_OFFSET) {
                return false
            }
            // DownloadManager Actions
            DownloadManager.moveLabel(fromPosition - LABEL_OFFSET, toPosition - LABEL_OFFSET)
            val item = mLabels.removeAt(fromPosition)
            mLabels.add(toPosition, item)
            mLabelAdapter?.notifyItemMoved(fromPosition, toPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
    }

    private inner class DownloadItemTouchHelperCallback : ItemTouchHelper.Callback() {
        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ): Int = makeMovementFlags(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0,
        )

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val fromPosition = viewHolder.bindingAdapterPosition
            val toPosition = target.bindingAdapterPosition
            if (fromPosition == toPosition) {
                return false
            }
            // DownloadManager Actions
            when (mLabel) {
                null -> {
                    DownloadManager.moveDownload(fromPosition, toPosition)
                }

                getString(R.string.default_download_label_name) -> {
                    DownloadManager.moveDownload(null, fromPosition, toPosition)
                }

                else -> {
                    DownloadManager.moveDownload(mLabel, fromPosition, toPosition)
                }
            }
            mList?.let {
                if (fromPosition in it.indices && toPosition in it.indices) {
                    val moved = it.removeAt(fromPosition)
                    it.add(toPosition, moved)
                }
            }
            mAdapter?.notifyItemMoved(fromPosition, toPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
    }

    companion object {
        const val KEY_GID = "gid"
        const val KEY_ACTION = "action"
        const val ACTION_CLEAR_DOWNLOAD_SERVICE = "clear_download_service"
        private val PATTERN_AUTHOR = Regex("^(?:\\([^\\[\\]()]+\\))?\\s*\\[([^\\[\\]]+)]")
        private val PATTERN_NAME = Regex("^(?:\\([^\\[\\]()]+\\))?\\s*(?:\\[[^\\[\\]]+])?\\s*(.+)")
        private const val KEY_LABEL = "label"
        private const val LABEL_OFFSET = 2
        private const val PAGE_FETCH_BATCH_INTERVAL_MS = 1500L
        private const val PAYLOAD_STATE = 0
        private const val TYPE_KEYWORD = 5
        private const val TYPE_HAS_UPDATE = 6
        private const val TYPE_DUPLICATE = 7
        private const val SORT_TITLE_SIMILARITY = 11
        private const val PREF_DOWNLOAD_PAGES = "download_pages_cache"

        private fun getAuthor(title: String): String {
            val matcher = PATTERN_AUTHOR.find(title) ?: return ""
            return matcher.groupValues[1].trim { it <= ' ' }
        }

        private fun getName(title: String): String {
            val matcher = PATTERN_NAME.find(title) ?: return title
            return matcher.groupValues[1].trim { it <= ' ' }
        }
    }
}
