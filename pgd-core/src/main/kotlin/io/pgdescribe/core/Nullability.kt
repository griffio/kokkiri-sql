package io.pgdescribe.core

import java.sql.ResultSetMetaData
import kotlinx.serialization.Serializable

@Serializable
public enum class NullabilitySource {
    BASE_COLUMN, OUTER_JOIN, GROUPING_SETS, EXPRESSION_PROOF, CONSERVATIVE_FALLBACK, DIRECTIVE_OVERRIDE,
}

@Serializable
public data class NullabilityEvidence(val source: NullabilitySource, val explanation: String)

/**
 * Decides whether a result column can be NULL.
 *
 * Postgres' RowDescription carries no nullability, so the only real evidence is
 * the catalog entry for the base column a result column passes through.
 * pgjdbc already performs that lookup by table OID and attribute number, which
 * is more precise than matching on a table *name* — but it answers with the
 * base column's own constraint, ignoring anything in the query that can turn a
 * NOT NULL column into a NULL result.
 *
 * So its answer is only trusted for statements that contain none of those
 * constructs. Everything else is nullable. That is wrong only in the safe
 * direction: a column may be typed nullable when it could have been proven
 * non-null, never the reverse.
 *
 * When libpg_query is installed, [JoinFacts] narrows this from "the statement
 * contains an outer join, so nothing is provable" to "these relations are on a
 * nullable side", and proves the expressions SQL defines as never NULL —
 * `count(...)`, `EXISTS` and friends, see [ExpressionNullability]. Without it
 * the keyword scan below is the fallback, and it is wrong only in the same
 * safe direction.
 *
 * See `PgJdbcNullabilityProbeTest`, which pins the pgjdbc behaviour relied on
 * here so a change to it is noticed.
 */
internal object Nullability {

    private val DEMOTING = Regex(
        """\b(?:(?:LEFT|RIGHT|FULL)\s+(?:OUTER\s+)?JOIN|ROLLUP|CUBE|GROUPING\s+SETS)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * True when the statement contains something that can make an otherwise
     * NOT NULL column come back NULL. Run against masked SQL so a keyword
     * inside a string literal or comment does not count.
     */
    fun demotingConstruct(maskedSql: String): String? = DEMOTING.find(maskedSql)?.value

    fun resolve(
        query: ParsedQuery,
        maskedSql: String,
        metaData: ResultSetMetaData?,
        columns: List<ColumnInfo>,
        facts: JoinFacts?,
    ): List<ColumnInfo> {
        val fallback = if (facts == null) demotingConstruct(maskedSql) else null
        // Proofs about expressions are positional, so they count only when the
        // target list the parser saw is the result Postgres described.
        val aligned = facts?.takeIf { it.targetCount == columns.size }
        return columns.map { column ->
            val baseTable = column.baseTable?.lowercase()
            when {
                column.label in query.notNullOverrides -> column.withEvidence(
                    false, NullabilitySource.DIRECTIVE_OVERRIDE, "The -- notnull directive marks this column non-NULL.",
                )
                column.label in query.nullableOverrides -> column.withEvidence(
                    true, NullabilitySource.DIRECTIVE_OVERRIDE, "The -- nullable directive marks this column nullable.",
                )
                // Ahead of the outer-join rules: count(*) and EXISTS cannot be
                // NULL whichever side of a join they read from.
                column.index in aligned?.provenNonNull.orEmpty() -> column.withEvidence(
                    false, NullabilitySource.EXPRESSION_PROOF,
                    aligned?.expressionProofs?.get(column.index) ?: "The parse tree proves the expression non-NULL.",
                )
                facts?.demotesEverything == true -> column.withEvidence(
                    true, NullabilitySource.GROUPING_SETS, "Grouping sets can introduce NULLs in grouped results.",
                )
                fallback != null -> column.withEvidence(
                    true, NullabilitySource.CONSERVATIVE_FALLBACK,
                    "Conservative analysis marks this column nullable because the statement contains $fallback.",
                )
                // The null check is not defensive: a column with no base
                // relation — an aggregate, an EXISTS, a scalar subquery — passes
                // through from no column at all, so the parse tree has nothing
                // to say about it and pgjdbc answers instead. Asking anyway
                // threw, because JoinFacts.nullableRelations is a sorted set and
                // TreeSet.contains(null) is specified to throw.
                facts != null && baseTable != null && baseTable in facts.nullableRelations -> column.withEvidence(
                    true, NullabilitySource.OUTER_JOIN, "Outer join analysis places ${column.baseTable} on a nullable side.",
                )
                else -> fromCatalog(column, metaData)
            }
        }
    }

    fun fromCatalog(column: ColumnInfo, metaData: ResultSetMetaData?): ColumnInfo {
        val base = if (column.baseTable != null && column.baseColumn != null) {
            "Base column ${column.baseTable}.${column.baseColumn}"
        } else {
            "PostgreSQL column metadata"
        }
        return when (runCatching { metaData?.isNullable(column.index) }.getOrNull()) {
            ResultSetMetaData.columnNoNulls -> column.withEvidence(false, NullabilitySource.BASE_COLUMN, "$base reports NOT NULL.")
            ResultSetMetaData.columnNullable -> column.withEvidence(true, NullabilitySource.BASE_COLUMN, "$base allows NULL.")
            else -> column.withEvidence(
                true, NullabilitySource.CONSERVATIVE_FALLBACK,
                "No base-column constraint or expression proof establishes nullability.",
            )
        }
    }

    private fun ColumnInfo.withEvidence(nullable: Boolean, source: NullabilitySource, explanation: String): ColumnInfo =
        copy(nullable = nullable, nullabilityEvidence = NullabilityEvidence(source, explanation))

    /** Overrides that name a column the query does not actually return. */
    fun unknownOverrides(query: ParsedQuery, columns: List<ColumnInfo>): List<Diagnostic> {
        val labels = columns.map { it.label }.toSet()
        return (query.notNullOverrides + query.nullableOverrides)
            .filterNot { it in labels }
            .sorted()
            .map { name ->
                Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.UNKNOWN_OVERRIDE,
                    file = query.file.toString(),
                    line = query.headerLine,
                    query = query.name,
                    message = "Query '${query.name}' overrides nullability for '$name', " +
                        "which is not one of its result columns.",
                    hint = when {
                        name in query.paramNames ->
                            "'$name' is a parameter, and overrides only describe result columns. " +
                                "To let it accept NULL, write `$name?` on the `-- params:` line."
                        labels.isEmpty() -> "This statement returns no columns."
                        else -> "Its columns are: " + labels.joinToString(", ") + "."
                    },
                )
            }
    }
}
