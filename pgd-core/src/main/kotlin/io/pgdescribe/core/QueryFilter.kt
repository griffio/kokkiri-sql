package io.pgdescribe.core

import org.postgresql.core.Parser
import org.postgresql.core.SqlCommandType

public data class ParsedPredicate(
    val name: String,
    val sql: String,
    val paramNames: List<String>,
    val nullableParams: Set<String>,
    val line: Int,
)

public data class AnalyzedPredicate(
    val predicate: ParsedPredicate,
    val params: List<ParamInfo>,
    /** Parenthesized expression with JDBC placeholders. */
    val jdbcSql: String,
    val bindings: List<Int>,
)

public data class AnalyzedFilter(
    /** The TRUE token in the base JDBC SQL. */
    val slot: IntRange,
    val bindingsBefore: Int,
    val predicates: List<AnalyzedPredicate>,
)

/** Checks the boundaries of a splice; PostgreSQL checks the SQL itself. */
internal object QueryFilter {
    const val MARKER = "/* pgd:filter */"
    private val TOKEN = Regex("""[\p{L}_][\p{L}\p{N}_$]*|\S""")
    private val WHERE_SUFFIX = setOf("GROUP", "HAVING", "WINDOW", "ORDER", "LIMIT", "OFFSET", "FETCH", "FOR")
    private val SET_OPERATORS = setOf("UNION", "INTERSECT", "EXCEPT")

    fun markers(sql: String, rewritten: SqlRewriter.Rewritten): List<IntRange> =
        rewritten.blockComments.filter { sql.substring(it) == MARKER }

    fun slot(sql: String, rewritten: SqlRewriter.Rewritten, marker: IntRange): IntRange? {
        val tokens = topLevelTokens(rewritten) ?: return null
        val slot = tokens.indexOfFirst { it.range.first > marker.last }
        if (slot < 0 || tokens[slot].value.uppercase() != "TRUE" ||
            sql.substring(marker.last + 1, tokens[slot].range.first).any { !it.isWhitespace() }
        ) return null

        val words = tokens.map { it.value.uppercase() }
        val where = words.indexOf("WHERE")
        if (where < 0 || where >= slot ||
            words.subList(where, slot) !in listOf(listOf("WHERE"), listOf("WHERE", "(", ")", "AND")) ||
            words.getOrNull(slot + 1)?.let { it !in WHERE_SUFFIX } == true ||
            words.any { it in SET_OPERATORS }
        ) return null

        val statement = Parser.parseJdbcSql(rewritten.jdbcSql, true, true, true, false, true).singleOrNull()
        if (statement?.command?.type != SqlCommandType.SELECT) return null
        return tokens[slot].range
    }

    fun expression(rewritten: SqlRewriter.Rewritten): String? {
        if (topLevelTokens(rewritten) == null) return null
        // Keep a trailing line comment inside the new parentheses.
        return "(\n${rewritten.jdbcSql}\n)"
    }

    private fun topLevelTokens(rewritten: SqlRewriter.Rewritten): List<MatchResult>? {
        if (!rewritten.terminated) return null
        val expected = ArrayDeque<String>()
        val tokens = mutableListOf<MatchResult>()
        for (token in TOKEN.findAll(rewritten.masked)) {
            if (expected.isEmpty()) tokens += token
            when (token.value) {
                "(" -> expected.addLast(")")
                "[" -> expected.addLast("]")
                ")", "]" -> {
                    if (expected.removeLastOrNull() != token.value) return null
                    if (expected.isEmpty()) tokens += token
                }
                ";" -> return null
            }
        }
        return tokens.takeIf { expected.isEmpty() }
    }

    fun problem(query: ParsedQuery, line: Int, message: String, hint: String? = null): Diagnostic = Diagnostic(
        severity = Severity.ERROR,
        code = Diagnostic.FILTER_FORM,
        file = query.file.toString(),
        line = line,
        query = query.name,
        message = message,
        hint = hint,
    )
}
