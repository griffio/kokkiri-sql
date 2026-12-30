package io.pgdescribe.core

import java.sql.Connection
import java.sql.ParameterMetaData
import java.sql.SQLException
import org.postgresql.PGResultSetMetaData

public data class ParamInfo(
    /** The `$n` as written in the query file. */
    val index: Int,
    val name: String?,
    val typeName: String?,
    /** How many times `$n` appears; each occurrence is a separate JDBC bind. */
    val occurrences: Int,
    /** Declared `name?` on the `-- params:` line, so NULL may be bound. */
    val nullable: Boolean = false,
)

public data class ColumnInfo(
    val index: Int,
    val label: String,
    val typeName: String?,
    /** Non-null when the column is a straight passthrough from a base relation. */
    val baseTable: String?,
    val baseColumn: String?,
    /** See [Nullability]; conservative, so this may be true where a proof was possible. */
    val nullable: Boolean = true,
    val nullabilityEvidence: NullabilityEvidence? = null,
    /** Schema reported by pgjdbc for direct base-column results, when available. */
    val baseSchema: String? = null,
)

public data class AnalyzedQuery(
    val query: ParsedQuery,
    val params: List<ParamInfo>,
    val columns: List<ColumnInfo>,
    /** The `?`-placeholder form actually sent to the server, and later generated. */
    val jdbcSql: String,
    /** For each `?` in [jdbcSql], the `$n` whose value is bound there. */
    val bindings: List<Int>,
    /** A parser was available, but could not supply facts for this query. */
    val nullabilityFallback: Boolean = false,
    val filter: AnalyzedFilter? = null,
)

public data class QueryAnalysis(
    val analyzed: AnalyzedQuery?,
    val diagnostics: List<Diagnostic>,
)

/**
 * Asks Postgres what a statement means, instead of parsing it ourselves.
 *
 * `prepareStatement` is lazy in pgjdbc; requesting the metadata is what forces
 * the Parse/Describe round trip, so both calls are guarded.
 */
public class QueryAnalyzer(
    private val connection: Connection,
    /** Postgres' own parser, when one is installed. Null falls back to the keyword rule. */
    private val parser: SqlParser? = null,
) {

    public fun analyze(query: ParsedQuery): QueryAnalysis {
        val rewritten = SqlRewriter.toJdbc(query.sql)
        val markers = QueryFilter.markers(query.sql, rewritten)
        if (markers.isEmpty() && query.predicates.isEmpty()) {
            return if (query.cardinality.isCopy) analyzeCopy(query) else analyzePrepared(query, rewritten)
        }

        val jdbc = SqlRewriter.toJdbc(query.sql, nativeQuestionMarks = true)
        val marker = markers.singleOrNull()
        val slot = marker?.let { QueryFilter.slot(query.sql, jdbc, it) }
        val problem = when {
            query.cardinality != Cardinality.MANY -> "Optional WHERE filters require a :many SELECT."
            query.predicates.isEmpty() -> "The filter slot needs at least one predicate declaration."
            slot == null -> "Expected one filter slot at the end of the outer WHERE condition."
            else -> null
        }
        if (problem != null) {
            val line = markers.firstOrNull()?.let { query.sql.take(it.first).count { ch -> ch == '\n' } + query.sqlStartLine }
                ?: query.predicates.first().line
            return QueryAnalysis(null, listOf(QueryFilter.problem(
                query, line, problem,
                "Use `WHERE /* pgd:filter */ TRUE` or `WHERE (required_condition) AND /* pgd:filter */ TRUE`.",
            )))
        }

        val base = analyzePrepared(query, jdbc)
        val analyzed = base.analyzed ?: return base
        val before = SqlRewriter.toJdbc(query.sql.take(checkNotNull(slot).first), nativeQuestionMarks = true)
        val start = before.jdbcSql.length
        val jdbcSlot = start until start + slot.count()
        val diagnostics = base.diagnostics.toMutableList()
        val predicates = query.predicates.mapNotNull {
            analyzePredicate(query, it, jdbc.jdbcSql, jdbcSlot, before.bindings.size, diagnostics)
        }
        return QueryAnalysis(analyzed.copy(filter = AnalyzedFilter(jdbcSlot, before.bindings.size, predicates)), diagnostics)
    }

    /**
     * COPY is described through a stand-in SELECT, so the column list is checked
     * by Postgres exactly like every other statement.
     */
    private fun analyzeCopy(query: ParsedQuery): QueryAnalysis {
        val (copy, problems) = CopyStatement.parse(query)
        if (copy == null) return QueryAnalysis(null, problems)

        return try {
            connection.prepareStatement(copy.describeSql()).use { statement ->
                val resultMetaData = statement.metaData
                val columnCount = resultMetaData?.columnCount ?: 0
                val base = resultMetaData as? PGResultSetMetaData
                val columns = (1..columnCount).map { i ->
                    val column = ColumnInfo(
                        index = i,
                        label = copy.columns[i - 1],
                        typeName = runCatching { resultMetaData!!.getColumnTypeName(i) }.getOrNull(),
                        baseTable = runCatching { base?.getBaseTableName(i) }.getOrNull()?.ifEmpty { null }
                            ?: copy.table.substringAfterLast('.').trim('"'),
                        baseColumn = runCatching { base?.getBaseColumnName(i) }.getOrNull()?.ifEmpty { null }
                            ?: copy.columns[i - 1],
                        baseSchema = runCatching { base?.getBaseSchemaName(i) }.getOrNull()?.ifEmpty { null }
                            ?: copy.table.substringBeforeLast('.', "public").trim('"'),
                    )
                    Nullability.fromCatalog(column, resultMetaData)
                }
                QueryAnalysis(
                    analyzed = AnalyzedQuery(
                        query = query,
                        params = emptyList(),
                        columns = columns,
                        // COPY is sent verbatim; there is nothing to rewrite.
                        jdbcSql = query.sql,
                        bindings = emptyList(),
                    ),
                    diagnostics = emptyList(),
                )
            }
        } catch (e: SQLException) {
            QueryAnalysis(
                analyzed = null,
                diagnostics = listOf(
                    SqlErrors.toDiagnostic(
                        e = e,
                        code = Diagnostic.SQL_ERROR,
                        file = query.file.toString(),
                        sql = query.sql,
                        sqlStartLine = query.sqlStartLine,
                        queryName = query.name,
                    ),
                ),
            )
        }
    }

    private fun analyzePrepared(query: ParsedQuery, rewritten: SqlRewriter.Rewritten): QueryAnalysis {
        val diagnostics = mutableListOf<Diagnostic>()

        fun error(code: String, message: String, hint: String) {
            diagnostics += Diagnostic(
                severity = Severity.ERROR,
                code = code,
                file = query.file.toString(),
                line = query.sqlStartLine,
                query = query.name,
                message = message,
                hint = hint,
            )
        }

        return try {
            connection.prepareStatement(rewritten.jdbcSql).use { statement ->
                val parameterMetaData = statement.parameterMetaData
                val resultMetaData = statement.metaData

                val params = readParams(
                    parameterMetaData, rewritten.bindings, query.paramNames, query.nullableParams, 0, ::error,
                )

                val columnCount = resultMetaData?.columnCount ?: 0
                val base = resultMetaData as? PGResultSetMetaData
                val described = (1..columnCount).map { i ->
                    ColumnInfo(
                        index = i,
                        label = resultMetaData!!.getColumnLabel(i),
                        typeName = runCatching { resultMetaData.getColumnTypeName(i) }.getOrNull(),
                        baseTable = runCatching { base?.getBaseTableName(i) }.getOrNull()?.ifEmpty { null },
                        baseColumn = runCatching { base?.getBaseColumnName(i) }.getOrNull()?.ifEmpty { null },
                        baseSchema = runCatching { base?.getBaseSchemaName(i) }.getOrNull()?.ifEmpty { null },
                    )
                }

                // The parse tree is taken from the original `$n` form: `?` is not
                // valid Postgres syntax and libpg_query would reject it.
                val facts = parser?.parseTreeJson(query.sql)?.let {
                    ParseTree.joinFacts(it, NullabilityCatalog(connection))
                }
                val columns = Nullability.resolve(query, rewritten.masked, resultMetaData, described, facts)

                diagnostics += Nullability.unknownOverrides(query, columns)
                diagnostics += checkCardinality(query, columnCount)

                QueryAnalysis(
                    analyzed = AnalyzedQuery(
                        query = query,
                        params = params,
                        columns = columns,
                        jdbcSql = rewritten.jdbcSql,
                        bindings = rewritten.bindings,
                        nullabilityFallback = parser != null && facts == null,
                    ),
                    diagnostics = diagnostics,
                )
            }
        } catch (e: SQLException) {
            QueryAnalysis(
                analyzed = null,
                diagnostics = diagnostics + SqlErrors.toDiagnostic(
                    e = e,
                    code = Diagnostic.SQL_ERROR,
                    file = query.file.toString(),
                    sql = query.sql,
                    sqlStartLine = query.sqlStartLine,
                    queryName = query.name,
                ),
            )
        }
    }

    private fun analyzePredicate(
        query: ParsedQuery,
        predicate: ParsedPredicate,
        jdbcSql: String,
        slot: IntRange,
        bindingsBefore: Int,
        diagnostics: MutableList<Diagnostic>,
    ): AnalyzedPredicate? {
        val rewritten = SqlRewriter.toJdbc(predicate.sql, nativeQuestionMarks = true)
        val expression = QueryFilter.expression(rewritten)
        val subject = "Predicate '${predicate.name}'"
        if (expression == null) {
            diagnostics += QueryFilter.problem(
                query, predicate.line, "$subject must be a single Boolean expression.",
                "Check for unmatched delimiters or a statement terminator.",
            )
            return null
        }
        val variant = jdbcSql.replaceRange(slot, expression)
        return try {
            connection.prepareStatement(variant).use { statement ->
                val params = readParams(
                    statement.parameterMetaData, rewritten.bindings, predicate.paramNames, predicate.nullableParams,
                    bindingsBefore,
                ) { code, message, hint ->
                    diagnostics += QueryFilter.problem(query, predicate.line, "$subject. $message", hint).copy(code = code)
                }
                AnalyzedPredicate(predicate, params, expression, rewritten.bindings)
            }
        } catch (e: SQLException) {
            diagnostics += SqlErrors.toDiagnostic(
                e, Diagnostic.SQL_ERROR, query.file.toString(), predicate.sql, predicate.line, query.name,
                messagePrefix = "$subject. ",
            ).copy(line = predicate.line, column = null)
            null
        }
    }

    private fun readParams(
        metadata: ParameterMetaData,
        bindings: List<Int>,
        names: List<String>,
        nullable: Set<String>,
        bindingsBefore: Int,
        error: (String, String, String) -> Unit,
    ): List<ParamInfo> {
        val typesByPlaceholder = linkedMapOf<Int, MutableList<String?>>()
        bindings.forEachIndexed { position, original ->
            val type = runCatching { metadata.getParameterTypeName(bindingsBefore + position + 1) }.getOrNull()
            typesByPlaceholder.getOrPut(original) { mutableListOf() } += type
        }
        return typesByPlaceholder.toSortedMap().map { (original, types) ->
            val typeName = types.first()
            if (typeName.isNullOrBlank() || typeName in UNRESOLVED) {
                error(
                    Diagnostic.UNRESOLVED_PARAM,
                    "Postgres could not determine the type of parameter \$$original.",
                    "Add an explicit cast at the placeholder, e.g. \$$original::uuid.",
                )
            } else if (types.distinct().size > 1) {
                error(
                    Diagnostic.PARAM_TYPE_CONFLICT,
                    "Parameter \$$original is used in ${types.size} places and Postgres inferred " +
                        "different types for them: ${types.joinToString(", ") { it ?: "unknown" }}.",
                    "Cast every occurrence to the same type, e.g. \$$original::text.",
                )
            }
            val name = names.getOrNull(original - 1)
            ParamInfo(original, name, typeName, types.size, name != null && name in nullable)
        }
    }

    private fun checkCardinality(query: ParsedQuery, columnCount: Int): List<Diagnostic> = when {
        query.cardinality.expectsRows && columnCount == 0 -> listOf(
            Diagnostic(
                severity = Severity.ERROR,
                code = Diagnostic.CARDINALITY_MISMATCH,
                file = query.file.toString(),
                line = query.headerLine,
                query = query.name,
                message = "Query '${query.name}' is declared ${query.cardinality.tag} " +
                    "but returns no columns.",
                hint = "Add a RETURNING clause, or change the tag to ${Cardinality.EXEC.tag} " +
                    "or ${Cardinality.EXECROWS.tag}.",
            ),
        )

        !query.cardinality.expectsRows && columnCount > 0 -> listOf(
            Diagnostic(
                severity = Severity.WARNING,
                code = Diagnostic.CARDINALITY_MISMATCH,
                file = query.file.toString(),
                line = query.headerLine,
                query = query.name,
                message = "Query '${query.name}' is declared ${query.cardinality.tag} " +
                    "but returns $columnCount column(s), which will be discarded.",
                hint = "Change the tag to ${Cardinality.MANY.tag} or ${Cardinality.ONE.tag} to read them.",
            ),
        )

        else -> emptyList()
    }

    private companion object {
        val UNRESOLVED = setOf("unknown", "???", "void")
    }
}
