package io.pgdescribe.core

import org.postgresql.core.Parser

/** Finds wildcard targets for a warning. PostgreSQL still validates every statement. */
internal object WildcardProjection {
    private val ends = setOf(
        "FROM", "INTO", "WHERE", "GROUP", "HAVING", "WINDOW", "ORDER", "LIMIT", "OFFSET",
        "FETCH", "FOR", "UNION", "INTERSECT", "EXCEPT", ";",
    )
    private val targetEnds = ends + setOf(",", ")", "AS")

    fun firstOffset(sql: String): Int? {
        val tokens = tokenize(sql)
        val targetStarts = mutableListOf(-1)
        for ((i, token) in tokens.withIndex()) {
            val depth = targetStarts.lastIndex
            val start = targetStarts[depth]
            when (token.text) {
                "(" -> {
                    val after = if (i == start) afterParentheses(tokens, i) else null
                    // Parentheses can wrap an entire target, e.g. SELECT (t.*).
                    targetStarts += if (after != null && endsTarget(tokens, after)) i + 1 else -1
                }
                "[" -> targetStarts += -1
                ")", "]" -> if (depth > 0) targetStarts.removeLast()
                "SELECT" -> targetStarts[depth] = selectTargetStart(tokens, i + 1)
                "RETURNING" -> targetStarts[depth] = i + 1
                "," -> if (start >= 0 && i >= start) targetStarts[depth] = i + 1
                "*" -> if (start >= 0 && i >= start) {
                    val qualified = i > start && isQualifiedTarget(tokens, start, i)
                    if ((i == start || qualified) && endsTarget(tokens, i + 1)) {
                        return token.offset
                    }
                }
                in ends -> if (i >= start) targetStarts[depth] = -1
            }
        }
        return null
    }

    private fun endsTarget(tokens: List<Token>, index: Int): Boolean =
        tokens.getOrNull(index)?.text?.let { it in targetEnds } ?: true

    private fun selectTargetStart(tokens: List<Token>, from: Int): Int {
        val modifier = tokens.getOrNull(from)?.text
        if (modifier != "DISTINCT" && modifier != "ALL") return from
        if (modifier == "DISTINCT" && tokens.getOrNull(from + 1)?.text == "ON") {
            return afterParentheses(tokens, from + 2) ?: from + 1
        }
        return from + 1
    }

    private fun isQualifiedTarget(tokens: List<Token>, start: Int, star: Int): Boolean {
        val dot = star - 1
        if (tokens[dot].text != ".") return false
        var next = if (tokens[start].identifier) start + 1 else afterParentheses(tokens, start) ?: return false
        while (next < dot && tokens[next].text == "." && tokens[next + 1].identifier) next += 2
        return next == dot
    }

    private fun afterParentheses(tokens: List<Token>, start: Int): Int? {
        if (tokens.getOrNull(start)?.text != "(") return null
        var depth = 0
        for (i in start until tokens.size) {
            when (tokens[i].text) {
                "(" -> depth++
                ")" -> if (--depth == 0) return i + 1
            }
        }
        return null
    }

    private data class Token(val text: String, val offset: Int, val identifier: Boolean = false)

    private fun tokenize(sql: String): List<Token> = buildList {
        val chars = sql.toCharArray()
        var i = 0
        while (i < chars.size) {
            val start = i
            val c = chars[i]
            if (c.isWhitespace()) {
                i++
                continue
            }
            when {
                sql.startsWith("--", i) -> i = Parser.parseLineComment(chars, i) + 1
                sql.startsWith("/*", i) -> i = Parser.parseBlockComment(chars, i) + 1
                c == '"' -> {
                    do {
                        i = Parser.parseDoubleQuotes(chars, i) + 1
                    } while (chars.getOrNull(i) == '"')
                    add(Token("", start, identifier = true))
                }
                c == '\'' -> {
                    i = Parser.parseSingleQuotes(chars, i, true) + 1
                    add(Token("", start))
                }
                c == '$' -> {
                    i = Parser.parseDollarQuotes(chars, i) + 1
                    add(Token("", start))
                }
                Parser.isIdentifierStartChar(c) -> {
                    i++
                    while (i < chars.size && Parser.isIdentifierContChar(chars[i])) i++
                    add(Token(sql.substring(start, i).uppercase(), start, identifier = true))
                }
                else -> {
                    i++
                    add(Token(c.toString(), start))
                }
            }
        }
    }
}
