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
package com.hippo.ehviewer.client

import android.util.Log
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.Filter
import java.util.Locale
import java.util.regex.Pattern

object EhFilter {
    private val mTitleFilterList: MutableList<Filter> = ArrayList()
    private val mUploaderFilterList: MutableList<Filter> = ArrayList()
    private val mTagFilterList: MutableList<Filter> = ArrayList()
    private val mTagNamespaceFilterList: MutableList<Filter> = ArrayList()
    private val mCommenterFilterList: MutableList<Filter> = ArrayList()
    private val mCommentFilterList: MutableList<Filter> = ArrayList()

    const val MODE_TITLE = 0
    const val MODE_UPLOADER = 1
    const val MODE_TAG = 2
    const val MODE_TAG_NAMESPACE = 3
    const val MODE_COMMENTER = 4
    private const val MODE_COMMENT = 5
    private val TAG = EhFilter::class.java.simpleName

    init {
        val list = EhDB.allFilter
        var i = 0
        val n = list.size
        while (i < n) {
            val filter = list[i]
            when (filter.mode) {
                MODE_TITLE -> {
                    filter.text = filter.text!!.lowercase(Locale.ROOT)
                    mTitleFilterList.add(filter)
                }

                MODE_TAG -> {
                    filter.text = filter.text!!.lowercase(Locale.ROOT)
                    mTagFilterList.add(filter)
                }

                MODE_TAG_NAMESPACE -> {
                    filter.text = filter.text!!.lowercase(Locale.ROOT)
                    mTagNamespaceFilterList.add(filter)
                }

                MODE_UPLOADER -> mUploaderFilterList.add(filter)

                MODE_COMMENTER -> mCommenterFilterList.add(filter)

                MODE_COMMENT -> mCommentFilterList.add(filter)

                else -> Log.d(TAG, "Unknown mode: " + filter.mode)
            }
            i++
        }
    }

    val titleFilterList: List<Filter>
        get() = mTitleFilterList
    val uploaderFilterList: List<Filter>
        get() = mUploaderFilterList
    val tagFilterList: List<Filter>
        get() = mTagFilterList
    val tagNamespaceFilterList: List<Filter>
        get() = mTagNamespaceFilterList
    val commenterFilterList: List<Filter>
        get() = mCommenterFilterList
    val commentFilterList: List<Filter>
        get() = mCommentFilterList

    fun applyTranslation(filter: Filter): String? {
        var text = filter.text ?: return null
        if (EhTagDatabase.isInitialized()) {
            when (filter.mode) {
                MODE_TAG_NAMESPACE -> {
                    EhTagDatabase.getTranslation(tag = text)?.let {
                        text = "$text ($it)"
                    }
                }

                MODE_TAG -> {
                    val parsed = parseConditionalTagRule(text)
                    if (parsed != null) {
                        val parts = ArrayList<String>()
                        parsed.first.forEachIndexed { idx, t ->
                            val prefix = if (idx == 0) "" else "+"
                            parts.add("$prefix${translateSingleTag(t)}")
                        }
                        parsed.second.forEach { t ->
                            parts.add("-${translateSingleTag(t)}")
                        }
                        text = parts.joinToString(" ")
                    } else {
                        text = translateSingleTag(text)
                    }
                }
            }
        }
        return text
    }

    @Synchronized
    fun addFilter(filter: Filter): Boolean {
        // enable filter by default before it is added to database
        filter.enable = true
        when (filter.mode) {
            MODE_TITLE, MODE_TAG, MODE_TAG_NAMESPACE -> {
                filter.text = filter.text!!.lowercase(Locale.ROOT)
            }
        }
        if (filter.mode == MODE_TITLE) {
            val existing = mTitleFilterList.find { it.text.equals(filter.text, ignoreCase = true) }
            if (existing != null) {
                return if (existing.enable != true) {
                    triggerFilter(existing)
                    true
                } else {
                    false
                }
            }
        }
        if (!EhDB.addFilter(filter)) return false
        when (filter.mode) {
            MODE_TITLE -> mTitleFilterList.add(filter)

            MODE_TAG -> mTagFilterList.add(filter)

            MODE_TAG_NAMESPACE -> mTagNamespaceFilterList.add(filter)

            MODE_UPLOADER -> mUploaderFilterList.add(filter)

            MODE_COMMENTER -> mCommenterFilterList.add(filter)

            MODE_COMMENT -> mCommentFilterList.add(filter)

            else -> Log.d(TAG, "Unknown mode: " + filter.mode)
        }
        return true
    }

    @Synchronized
    fun triggerFilter(filter: Filter) {
        EhDB.triggerFilter(filter)
    }

    @Synchronized
    fun deleteFilter(filter: Filter) {
        EhDB.deleteFilter(filter)
        when (filter.mode) {
            MODE_TITLE -> mTitleFilterList.remove(filter)
            MODE_TAG -> mTagFilterList.remove(filter)
            MODE_TAG_NAMESPACE -> mTagNamespaceFilterList.remove(filter)
            MODE_UPLOADER -> mUploaderFilterList.remove(filter)
            MODE_COMMENTER -> mCommenterFilterList.remove(filter)
            MODE_COMMENT -> mCommentFilterList.remove(filter)
            else -> Log.d(TAG, "Unknown mode: " + filter.mode)
        }
    }

    @Synchronized
    fun needTitles(): Boolean = mTitleFilterList.any { it.enable == true }

    @Synchronized
    fun hasTitleFilter(text: String): Boolean {
        val normalized = text.lowercase(Locale.ROOT)
        return mTitleFilterList.any { it.enable == true && it.text.equals(normalized, ignoreCase = true) }
    }

    @Synchronized
    fun deleteTitleFilter(text: String): Boolean {
        val normalized = text.lowercase(Locale.ROOT)
        val matches = mTitleFilterList.filter { it.text.equals(normalized, ignoreCase = true) }
        if (matches.isEmpty()) return false
        for (filter in matches) {
            deleteFilter(filter)
        }
        return true
    }

    @Synchronized
    fun needTags(): Boolean = mTagFilterList.isNotEmpty() || mTagNamespaceFilterList.isNotEmpty()

    @Synchronized
    fun needFullTags(): Boolean =
        mTagFilterList.any { it.enable == true } || mTagNamespaceFilterList.any { it.enable == true }

    @Synchronized
    fun filterTitle(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }

        // Check both English and Japanese titles with literal symbol preservation
        val title = info.title
        val titleJpn = info.titleJpn
        val filters: List<Filter> = mTitleFilterList
        if (filters.isNotEmpty() && (!title.isNullOrEmpty() || !titleJpn.isNullOrEmpty())) {
            var i = 0
            val n = filters.size
            while (i < n) {
                val f = filters[i]
                val pattern = f.text
                if (f.enable == true && !pattern.isNullOrEmpty()) {
                    if ((!title.isNullOrEmpty() && title.contains(pattern, ignoreCase = true)) ||
                        (!titleJpn.isNullOrEmpty() && titleJpn.contains(pattern, ignoreCase = true))
                    ) {
                        return false
                    }
                }
                i++
            }
        }
        return true
    }

    @Synchronized
    fun filterUploader(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }

        // Uploader
        val uploader = info.uploader
        val filters: List<Filter> = mUploaderFilterList
        if (null != uploader && filters.isNotEmpty()) {
            var i = 0
            val n = filters.size
            while (i < n) {
                if (filters[i].enable!! && uploader == filters[i].text) {
                    return false
                }
                i++
            }
        }
        return true
    }

    private fun normalizeRuleInput(raw: String): String = raw
        .replace('　', ' ')
        .replace('－', '-')
        .replace('—', '-')
        .replace('＋', '+')
        .replace('：', ':')
        .trim()
        .lowercase(Locale.ROOT)

    private fun cleanTagToken(raw: String): String = normalizeRuleInput(raw)
        .trim('"', ''')
        .removeSuffix("$")
        .trim()

    private fun matchTag(tag: String?, filter: String?): Boolean {
        if (null == tag || null == filter) {
            return false
        }
        val cleanTag = tag.trim().lowercase(Locale.ROOT)
        val cleanFilter = cleanTagToken(filter)
        if (cleanTag.isEmpty() || cleanFilter.isEmpty()) return false

        val tagNamespace: String?
        val tagName: String
        val filterNamespace: String?
        val filterName: String
        var index = cleanTag.indexOf(':')
        if (index < 0) {
            tagNamespace = null
            tagName = cleanTag
        } else {
            tagNamespace = cleanTag.substring(0, index).trim()
            tagName = cleanTag.substring(index + 1).trim()
        }
        index = cleanFilter.indexOf(':')
        if (index < 0) {
            filterNamespace = null
            filterName = cleanFilter
        } else {
            filterNamespace = cleanFilter.substring(0, index).trim()
            filterName = cleanFilter.substring(index + 1).trim()
        }
        return if (null != tagNamespace &&
            null != filterNamespace &&
            tagNamespace != filterNamespace
        ) {
            false
        } else {
            tagName == filterName
        }
    }

    private fun translateSingleTag(raw: String): String {
        val index = raw.indexOf(':')
        if (index > 0) {
            EhTagDatabase.getTranslation(
                EhTagDatabase.namespaceToPrefix(raw.substring(0, index)),
                raw.substring(index + 1),
            )?.let {
                return "$raw ($it)"
            }
        }
        return raw
    }

    /**
     * Parses a conditional tag filter rule such as:
     *   "male:yaoi -male:tomgirl"
     *   "yaoi -tomgirl -crossdressing"
     *   "yaoi +bara -tomgirl"
     * Returns Pair(requiredTags, excludedTags) if conditional operators are present,
     * or null if this is a plain single tag filter.
     */
    private fun parseConditionalTagRule(ruleText: String?): Pair<List<String>, List<String>>? {
        if (ruleText.isNullOrBlank()) return null
        val trimmed = normalizeRuleInput(ruleText)
        val hasOperator = trimmed.startsWith("-") ||
            trimmed.startsWith("+") ||
            trimmed.contains(" -") ||
            trimmed.contains(" +")
        if (!hasOperator) return null

        val required = ArrayList<String>()
        val excluded = ArrayList<String>()
        val parts = trimmed.split(Regex("""(?=(?:^|\s)[+-])"""))
        for (rawPart in parts) {
            val part = rawPart.trim()
            if (part.isEmpty()) continue
            when {
                part.startsWith("-") -> {
                    val t = cleanTagToken(part.substring(1))
                    if (t.isNotEmpty()) excluded.add(t)
                }
                part.startsWith("+") -> {
                    val t = cleanTagToken(part.substring(1))
                    if (t.isNotEmpty()) required.add(t)
                }
                else -> {
                    val t = cleanTagToken(part)
                    if (t.isNotEmpty()) required.add(t)
                }
            }
        }
        return if (required.isEmpty() && excluded.isEmpty()) null else Pair(required, excluded)
    }

    private fun matchTagRule(tags: Array<String>, filterText: String?): Boolean {
        val parsed = parseConditionalTagRule(filterText)
        if (parsed == null) {
            for (tag in tags) {
                if (matchTag(tag, filterText)) return true
            }
            return false
        }
        val (required, excluded) = parsed
        if (required.isEmpty()) return false
        for (req in required) {
            var found = false
            for (tag in tags) {
                if (matchTag(tag, req)) {
                    found = true
                    break
                }
            }
            if (!found) return false
        }
        for (exc in excluded) {
            for (tag in tags) {
                if (matchTag(tag, exc)) {
                    return false
                }
            }
        }
        return true
    }

    @Synchronized
    fun filterTag(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }

        // Tag
        val tags = info.simpleTags
        val filters: List<Filter> = mTagFilterList
        if (null != tags && filters.isNotEmpty()) {
            var i = 0
            val n = filters.size
            while (i < n) {
                if (filters[i].enable!! && matchTagRule(tags, filters[i].text)) {
                    return false
                }
                i++
            }
        }
        return true
    }

    private fun matchTagNamespace(tag: String?, filter: String?): Boolean {
        if (null == tag || null == filter) {
            return false
        }
        val tagNamespace: String
        val index = tag.indexOf(':')
        return if (index >= 0) {
            tagNamespace = tag.substring(0, index)
            tagNamespace == filter
        } else {
            false
        }
    }

    @Synchronized
    fun filterTagNamespace(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val tags = info.simpleTags
        val filters: List<Filter> = mTagNamespaceFilterList
        if (null != tags && filters.isNotEmpty()) {
            for (tag in tags) {
                var i = 0
                val n = filters.size
                while (i < n) {
                    if (filters[i].enable!! && matchTagNamespace(tag, filters[i].text)) {
                        return false
                    }
                    i++
                }
            }
        }
        return true
    }

    @Synchronized
    fun filterCommenter(commenter: String?): Boolean {
        if (null == commenter) {
            return false
        }
        val filters: List<Filter> = mCommenterFilterList
        if (filters.isNotEmpty()) {
            var i = 0
            val n = filters.size
            while (i < n) {
                if (filters[i].enable!! && commenter == filters[i].text) {
                    return false
                }
                i++
            }
        }
        return true
    }

    @Synchronized
    fun filterComment(comment: String?): Boolean {
        if (null == comment) {
            return false
        }
        val filters: List<Filter> = mCommentFilterList
        if (filters.isNotEmpty()) {
            var i = 0
            val n = filters.size
            while (i < n) {
                if (filters[i].enable!!) {
                    val p = Pattern.compile(filters[i].text!!)
                    val m = p.matcher(comment)
                    if (m.find()) return false
                }
                i++
            }
        }
        return true
    }
}
