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
package com.hippo.ehviewer.client

import com.hippo.ehviewer.client.data.GalleryInfo

object TitleSearchHelper {
    data class ParsedQuery(
        val serverQuery: String,
        val literalTitleTokens: List<String>,
    )

    private val BRACKET_PAIRS = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '（' to '）',
        '【' to '】',
        '「' to '」',
        '『' to '』',
        '《' to '》',
        '〈' to '〉',
        '〔' to '〕',
        '［' to '］',
        '｛' to '｝',
        '<' to '>',
    )

    private val CLOSING_BRACKETS = BRACKET_PAIRS.values.toSet()
    private val NON_ALNUM_SPLIT_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val SIMPLE_WORD_REGEX = Regex("""^[\p{L}\p{N}]+\*?$""")

    fun matchesTitle(info: GalleryInfo?, keyword: String?): Boolean {
        if (info == null) return false
        if (keyword.isNullOrEmpty()) return true
        val titleMatch = info.title?.contains(keyword, ignoreCase = true) == true
        if (titleMatch) return true
        return info.titleJpn?.contains(keyword, ignoreCase = true) == true
    }

    fun matchesAllTokens(info: GalleryInfo?, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        return tokens.all { matchesTitle(info, it) }
    }

    fun parseQuery(
        rawQuery: String?,
        allowShortTermLocalFilter: Boolean = false,
    ): ParsedQuery {
        val trimmed = rawQuery?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ParsedQuery("", emptyList())
        }

        val tokens = splitTopLevelTokens(trimmed)
        val serverTerms = ArrayList<String>()
        val literalTitleTokens = ArrayList<String>()

        for (token in tokens) {
            if (isEhSyntaxToken(token)) {
                serverTerms.add(token)
            } else if (SIMPLE_WORD_REGEX.matches(token)) {
                if (allowShortTermLocalFilter && isTooShortForEhServer(token)) {
                    val clean = token.trimEnd('*')
                    if (clean.isNotEmpty()) {
                        literalTitleTokens.add(clean)
                    }
                } else {
                    serverTerms.add(token)
                }
            } else {
                val literal = unquoteIfWrapped(token)
                if (literal.isNotEmpty()) {
                    literalTitleTokens.add(literal)
                    appendSafeServerTerms(literal, serverTerms, allowShortTermLocalFilter)
                }
            }
        }

        return ParsedQuery(
            serverQuery = serverTerms.joinToString(" "),
            literalTitleTokens = literalTitleTokens,
        )
    }

    fun buildServerQuery(
        rawQuery: String?,
        allowShortTermLocalFilter: Boolean = false,
    ): String = parseQuery(rawQuery, allowShortTermLocalFilter).serverQuery

    fun extractLiteralTitleTokens(
        rawQuery: String?,
        allowShortTermLocalFilter: Boolean = false,
    ): List<String> = parseQuery(rawQuery, allowShortTermLocalFilter).literalTitleTokens

    private fun splitTopLevelTokens(input: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        val bracketStack = ArrayDeque<Char>()

        for (ch in input) {
            if (ch == '"') {
                inQuotes = !inQuotes
                current.append(ch)
                continue
            }
            if (!inQuotes) {
                val close = BRACKET_PAIRS[ch]
                if (close != null) {
                    bracketStack.addLast(close)
                    current.append(ch)
                    continue
                }
                if (ch in CLOSING_BRACKETS && bracketStack.isNotEmpty() && bracketStack.last() == ch) {
                    bracketStack.removeLast()
                    current.append(ch)
                    continue
                }
                if (ch.isWhitespace() && bracketStack.isEmpty()) {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.setLength(0)
                    }
                    continue
                }
            }
            current.append(ch)
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }

    private fun isEhSyntaxToken(token: String): Boolean {
        if (token.isEmpty()) return false
        if (hasColonOutsideBrackets(token)) return true
        if (token.endsWith('$')) return true
        val first = token[0]
        if ((first == '-' || first == '~') && token.length > 1) {
            val second = token[1]
            if (second == '"' || second.isLetterOrDigit()) {
                return true
            }
        }
        return false
    }

    private fun hasColonOutsideBrackets(token: String): Boolean {
        var inQuotes = false
        var depth = 0
        for (ch in token) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                !inQuotes && BRACKET_PAIRS.containsKey(ch) -> depth++
                !inQuotes && ch in CLOSING_BRACKETS && depth > 0 -> depth--
                !inQuotes && depth == 0 && ch == ':' -> return true
            }
        }
        return false
    }

    private fun unquoteIfWrapped(token: String): String = if (token.length >= 2 && token.startsWith('"') && token.endsWith('"')) {
        token.substring(1, token.length - 1)
    } else {
        token
    }

    private fun appendSafeServerTerms(
        literal: String,
        serverTerms: MutableList<String>,
        allowShortTermLocalFilter: Boolean = false,
    ) {
        val pieces = literal.split(NON_ALNUM_SPLIT_REGEX)
        for (piece in pieces) {
            if (piece.isEmpty()) continue
            if (allowShortTermLocalFilter) {
                if (!isTooShortForEhServer(piece)) {
                    serverTerms.add(piece)
                }
            } else if (piece.length >= 3 || containsNonAsciiLetterOrDigit(piece)) {
                serverTerms.add(piece)
            }
        }
    }

    private fun isTooShortForEhServer(term: String): Boolean {
        val core = term.trimEnd('*')
        if (core.isEmpty()) return true
        return if (containsNonAsciiLetterOrDigit(core)) {
            core.length < 2
        } else {
            core.length < 3
        }
    }

    private fun containsNonAsciiLetterOrDigit(s: String): Boolean = s.any { it.code > 0x7F && it.isLetterOrDigit() }
}
