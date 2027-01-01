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

    private data class CompiledTagToken(
        val namespace: String?,
        val name: String,
    )

    private data class CompiledConditionalRule(
        val required: List<CompiledTagToken>,
        val excluded: List<CompiledTagToken>,
    )

    private val CONDITIONAL_SPLIT_REGEX = Regex("""(?=(?:^|\s)[+-])""")

    // Pre-compiled O(1) lookup caches rebuilt only when filters change
    private var mEnabledTitles: Array<String> = emptyArray()
    private var mEnabledUploaders: HashSet<String> = HashSet()
    private var mEnabledExactTags: HashSet<String> = HashSet()
    private var mEnabledBareTags: HashSet<String> = HashSet()
    private var mEnabledConditionalTagRules: List<CompiledConditionalRule> = emptyList()
    private var mEnabledTagNamespaces: HashSet<String> = HashSet()

    const val MODE_TITLE = 0
    const val MODE_UPLOADER = 1
    const val MODE_TAG = 2
    const val MODE_TAG_NAMESPACE = 3
    const val MODE_COMMENTER = 4
    const val MODE_COMMENT = 5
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
        rebuildCacheLocked()
    }

    private fun compileTagToken(raw: String): CompiledTagToken? {
        val clean = cleanTagToken(raw)
        if (clean.isEmpty()) return null
        val index = clean.indexOf(':')
        return if (index < 0) {
            CompiledTagToken(null, clean)
        } else {
            val ns = clean.substring(0, index).trim().ifEmpty { null }
            val name = clean.substring(index + 1).trim()
            if (name.isEmpty()) null else CompiledTagToken(ns, name)
        }
    }

    private fun rebuildCacheLocked() {
        val titles = ArrayList<String>(mTitleFilterList.size)
        for (f in mTitleFilterList) {
            val text = f.text
            if (f.enable == true && !text.isNullOrEmpty()) {
                titles.add(text.lowercase(Locale.ROOT))
            }
        }
        mEnabledTitles = titles.toTypedArray()

        val uploaders = HashSet<String>(mUploaderFilterList.size * 2)
        for (f in mUploaderFilterList) {
            val text = f.text
            if (f.enable == true && !text.isNullOrEmpty()) {
                uploaders.add(text)
            }
        }
        mEnabledUploaders = uploaders

        val exactTags = HashSet<String>(mTagFilterList.size * 2)
        val bareTags = HashSet<String>(mTagFilterList.size)
        val conditionalRules = ArrayList<CompiledConditionalRule>()
        for (f in mTagFilterList) {
            if (f.enable != true) continue
            val raw = f.text
            if (raw.isNullOrBlank()) continue
            val parsed = parseConditionalTagRule(raw)
            if (parsed == null) {
                val token = compileTagToken(raw) ?: continue
                if (token.namespace != null) {
                    exactTags.add("${token.namespace}:${token.name}")
                } else {
                    bareTags.add(token.name)
                }
            } else {
                val reqTokens = parsed.first.mapNotNull { compileTagToken(it) }
                if (reqTokens.isNotEmpty()) {
                    val excTokens = parsed.second.mapNotNull { compileTagToken(it) }
                    conditionalRules.add(CompiledConditionalRule(reqTokens, excTokens))
                }
            }
        }
        mEnabledExactTags = exactTags
        mEnabledBareTags = bareTags
        mEnabledConditionalTagRules = conditionalRules

        val namespaces = HashSet<String>(mTagNamespaceFilterList.size * 2)
        for (f in mTagNamespaceFilterList) {
            val text = f.text
            if (f.enable == true && !text.isNullOrEmpty()) {
                namespaces.add(text.trim().lowercase(Locale.ROOT))
            }
        }
        mEnabledTagNamespaces = namespaces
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
        rebuildCacheLocked()
        return true
    }

    @Synchronized
    fun triggerFilter(filter: Filter) {
        EhDB.triggerFilter(filter)
        rebuildCacheLocked()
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
        rebuildCacheLocked()
    }

    @Synchronized
    fun needTitles(): Boolean = mEnabledTitles.isNotEmpty()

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
    fun needTags(): Boolean =
        mEnabledExactTags.isNotEmpty() ||
            mEnabledBareTags.isNotEmpty() ||
            mEnabledConditionalTagRules.isNotEmpty() ||
            mEnabledTagNamespaces.isNotEmpty()

    @Synchronized
    fun needConditionalTags(): Boolean = mEnabledConditionalTagRules.isNotEmpty()

    @Synchronized
    fun needFullTags(): Boolean = mEnabledConditionalTagRules.isNotEmpty()

    @Synchronized
    fun filterTitle(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val patterns = mEnabledTitles
        if (patterns.isEmpty()) {
            return true
        }

        // Pre-lowercase once per gallery instead of case-folding on every pattern
        val titleLower = info.title?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        val titleJpnLower = info.titleJpn?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        if (titleLower == null && titleJpnLower == null) {
            return true
        }

        for (pattern in patterns) {
            if ((titleLower != null && titleLower.contains(pattern)) ||
                (titleJpnLower != null && titleJpnLower.contains(pattern))
            ) {
                return false
            }
        }
        return true
    }

    @Synchronized
    fun filterUploader(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val uploader = info.uploader ?: return true
        val uploaders = mEnabledUploaders
        if (uploaders.isEmpty()) return true
        return !uploaders.contains(uploader)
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
        .trim('"', '\'')
        .removeSuffix("$")
        .trim()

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
        val parts = trimmed.split(CONDITIONAL_SPLIT_REGEX)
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

    private fun matchesCompiledToken(
        tagExactSet: HashSet<String>,
        tagNameSet: HashSet<String>,
        token: CompiledTagToken,
    ): Boolean = if (token.namespace != null) {
        tagExactSet.contains("${token.namespace}:${token.name}")
    } else {
        tagNameSet.contains(token.name)
    }

    /**
     * Fast pre-API check using only plain tags & namespaces (safe even on partial HTML tags).
     */
    @Synchronized
    fun filterPlainTagAndNamespace(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val tags = info.simpleTags ?: return true
        val exactSet = mEnabledExactTags
        val bareSet = mEnabledBareTags
        val nsSet = mEnabledTagNamespaces
        if (exactSet.isEmpty() && bareSet.isEmpty() && nsSet.isEmpty()) {
            return true
        }
        for (rawTag in tags) {
            val clean = rawTag.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) continue
            val colon = clean.indexOf(':')
            if (colon < 0) {
                if (bareSet.contains(clean)) return false
            } else {
                val ns = clean.substring(0, colon).trim()
                val name = clean.substring(colon + 1).trim()
                if (nsSet.contains(ns)) return false
                if (bareSet.contains(name)) return false
                if (exactSet.contains("$ns:$name")) return false
            }
        }
        return true
    }

    @Synchronized
    fun filterTag(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val tags = info.simpleTags ?: return true
        val exactSet = mEnabledExactTags
        val bareSet = mEnabledBareTags
        val conditionalRules = mEnabledConditionalTagRules
        if (exactSet.isEmpty() && bareSet.isEmpty() && conditionalRules.isEmpty()) {
            return true
        }

        val tagExactSet = if (conditionalRules.isNotEmpty()) HashSet<String>(tags.size * 2) else null
        val tagNameSet = if (conditionalRules.isNotEmpty()) HashSet<String>(tags.size * 2) else null

        for (rawTag in tags) {
            val clean = rawTag.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) continue
            val colon = clean.indexOf(':')
            if (colon < 0) {
                if (bareSet.contains(clean)) return false
                tagNameSet?.add(clean)
            } else {
                val ns = clean.substring(0, colon).trim()
                val name = clean.substring(colon + 1).trim()
                if (bareSet.contains(name)) return false
                val normalized = "$ns:$name"
                if (exactSet.contains(normalized)) return false
                tagExactSet?.add(normalized)
                tagNameSet?.add(name)
            }
        }

        if (conditionalRules.isNotEmpty() && tagExactSet != null && tagNameSet != null) {
            for (rule in conditionalRules) {
                var allRequiredMatched = true
                for (req in rule.required) {
                    if (!matchesCompiledToken(tagExactSet, tagNameSet, req)) {
                        allRequiredMatched = false
                        break
                    }
                }
                if (!allRequiredMatched) continue

                var anyExcludedMatched = false
                for (exc in rule.excluded) {
                    if (matchesCompiledToken(tagExactSet, tagNameSet, exc)) {
                        anyExcludedMatched = true
                        break
                    }
                }
                if (!anyExcludedMatched) {
                    return false
                }
            }
        }
        return true
    }

    @Synchronized
    fun filterTagNamespace(info: GalleryInfo?): Boolean {
        if (null == info) {
            return false
        }
        val tags = info.simpleTags ?: return true
        val nsSet = mEnabledTagNamespaces
        if (nsSet.isEmpty()) return true
        for (rawTag in tags) {
            val colon = rawTag.indexOf(':')
            if (colon > 0) {
                val ns = rawTag.substring(0, colon).trim().lowercase(Locale.ROOT)
                if (nsSet.contains(ns)) return false
            }
        }
        return true
    }

    @Synchronized
    fun filterCommenter(commenter: String?): Boolean {
        if (null == commenter) {
            return false
        }

        // Commenter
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

        // Comment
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
