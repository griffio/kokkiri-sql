package io.pgdescribe.core

import java.sql.Connection

/** Narrow catalog facts used only when a parse-tree proof needs them. */
internal class NullabilityCatalog(private val connection: Connection) {

    data class BaseColumn(
        val notNull: Boolean,
        val typeName: String,
        val typeSchema: String,
        val relationKind: String,
    )

    fun baseColumn(schema: String?, relation: String, column: String): BaseColumn? = runCatching {
        val qualifiedRelation = buildString {
            if (schema != null) append(quoteIdentifier(schema)).append('.')
            append(quoteIdentifier(relation))
        }
        connection.prepareStatement(
            """
            SELECT a.attnotnull, t.typname, type_ns.nspname, c.relkind
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            JOIN pg_catalog.pg_namespace type_ns ON type_ns.oid = t.typnamespace
            WHERE c.oid = pg_catalog.to_regclass(?)
              AND a.attname = ? AND a.attnum > 0 AND NOT a.attisdropped
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, qualifiedRelation)
            statement.setString(2, column)
            statement.executeQuery().use { result ->
                if (!result.next()) null else BaseColumn(
                    notNull = result.getBoolean(1),
                    typeName = result.getString(2),
                    typeSchema = result.getString(3),
                    relationKind = result.getString(4),
                )
            }
        }
    }.getOrNull()

    /**
     * Confirms that an unqualified call cannot be captured by a visible
     * same-named user function. The analyzed query has already been accepted
     * by PostgreSQL, so the built-in aggregate is then the only candidate.
     */
    fun isUnambiguousBuiltinAggregate(
        functionName: List<String>,
        name: String,
        inputTypeName: String? = null,
    ): Boolean {
        if (functionName.lastOrNull() != name) return false
        val exists = when (name) {
            "string_agg" -> inputTypeName?.let(::builtinStringAggExists) == true
            else -> builtinAggregateExists(name)
        }
        return when (functionName.size) {
            2 -> functionName[0] == "pg_catalog" && exists
            1 -> exists && !hasVisibleNonCatalogFunction(name)
            else -> false
        }
    }

    /** A symbol resolves only to PostgreSQL operators with strict functions. */
    fun isUnambiguousBuiltinArithmeticOperator(operatorName: List<String>): Boolean {
        val name = operatorName.lastOrNull() ?: return false
        if (name !in setOf("+", "-", "*")) return false
        val builtin = builtinArithmeticOperatorExists(name)
        return when (operatorName.size) {
            2 -> operatorName[0] == "pg_catalog" && builtin
            1 -> builtin && !hasVisibleNonCatalogOperator(name)
            else -> false
        }
    }

    private fun builtinArithmeticOperatorExists(name: String): Boolean = runCatching {
        connection.prepareStatement(
            """
            SELECT COALESCE(bool_and(p.proisstrict), false)
            FROM pg_catalog.pg_operator o
            JOIN pg_catalog.pg_namespace n ON n.oid = o.oprnamespace
            JOIN pg_catalog.pg_proc p ON p.oid = o.oprcode
            WHERE n.nspname = 'pg_catalog' AND o.oprname = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }.getOrDefault(false)

    private fun hasVisibleNonCatalogOperator(name: String): Boolean = runCatching {
        connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_operator o
                JOIN pg_catalog.pg_namespace n ON n.oid = o.oprnamespace
                WHERE o.oprname = ? AND n.nspname <> 'pg_catalog'
                  AND pg_catalog.pg_operator_is_visible(o.oid)
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }.getOrDefault(true)

    private fun builtinStringAggExists(inputTypeName: String): Boolean {
        if (inputTypeName !in setOf("text", "bytea")) return false
        return runCatching {
            connection.prepareStatement(
                """
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_proc p
                    WHERE p.oid = pg_catalog.to_regprocedure(?)
                      AND p.prokind = 'a'
                )
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, "pg_catalog.string_agg($inputTypeName,$inputTypeName)")
                statement.executeQuery().use { it.next() && it.getBoolean(1) }
            }
        }.getOrDefault(false)
    }

    private fun builtinAggregateExists(name: String): Boolean = runCatching {
        connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'pg_catalog' AND p.proname = ? AND p.prokind = 'a'
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }.getOrDefault(false)

    private fun hasVisibleNonCatalogFunction(name: String): Boolean = runCatching {
        connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                WHERE p.proname = ? AND n.nspname <> 'pg_catalog'
                  AND pg_catalog.pg_function_is_visible(p.oid)
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    }.getOrDefault(true)

    private fun quoteIdentifier(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""
}
