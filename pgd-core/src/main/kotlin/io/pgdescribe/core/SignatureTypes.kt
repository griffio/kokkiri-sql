package io.pgdescribe.core

import java.sql.Connection
import java.sql.SQLWarning
import org.postgresql.core.BaseConnection
import org.postgresql.core.Field
import org.postgresql.core.Query
import org.postgresql.core.QueryExecutor
import org.postgresql.core.ResultCursor
import org.postgresql.core.ResultHandlerBase
import org.postgresql.core.Tuple
import org.postgresql.jdbc.PreferQueryMode

internal data class SignatureTypes(
    val params: Map<Int, List<String>>,
    val columns: List<String>,
    val predicateParams: Map<String, Map<Int, List<String>>> = emptyMap(),
)

/**
 * JDBC type names can lose the schema of a type on the search path, and can
 * report `serial` for an integer backed by a sequence. Resolve Parse/Describe
 * OIDs within each scratch database and compare the resulting names.
 */
internal class SignatureTypeReader(connection: Connection) {
    private val executor = connection.unwrap(BaseConnection::class.java).queryExecutor

    init {
        require(executor.preferQueryMode != PreferQueryMode.SIMPLE) {
            "Compatibility checking requires extended query mode. Remove preferQueryMode=simple from the JDBC URL."
        }
    }

    private val names = connection.createStatement().use { statement ->
        statement.executeQuery(
            """
            SELECT t.oid::bigint,
                   pg_catalog.quote_ident(n.nspname) || '.' ||
                   pg_catalog.quote_ident(COALESCE(element.typname, t.typname)) ||
                   CASE WHEN element.oid IS NULL THEN '' ELSE '[]' END
            FROM pg_catalog.pg_type t
            LEFT JOIN pg_catalog.pg_type element ON element.typarray = t.oid
            JOIN pg_catalog.pg_namespace n ON n.oid = COALESCE(element.typnamespace, t.typnamespace)
            """.trimIndent(),
        ).use { rows ->
            buildMap {
                while (rows.next()) put(rows.getLong(1), rows.getString(2))
            }
        }
    }

    fun read(analyzed: AnalyzedQuery): SignatureTypes {
        val sql = if (analyzed.query.cardinality.isCopy) {
            checkNotNull(CopyStatement.parse(analyzed.query).first).describeSql()
        } else {
            analyzed.jdbcSql
        }
        val (parameterTypes, columnTypes) = describe(sql)
        check(columnTypes.size == analyzed.columns.size && parameterTypes.size == analyzed.bindings.size) {
            "Unexpected signature metadata for ${analyzed.query.name}."
        }
        val predicateParams = analyzed.filter?.let { filter ->
            filter.predicates.associate { predicate ->
                val variant = sql.replaceRange(filter.slot, predicate.jdbcSql)
                val (types, _) = describe(variant)
                val localTypes = types.drop(filter.bindingsBefore).take(predicate.bindings.size)
                predicate.predicate.name to typesByPlaceholder(predicate.bindings, localTypes)
            }
        }.orEmpty()
        return SignatureTypes(typesByPlaceholder(analyzed.bindings, parameterTypes), columnTypes, predicateParams)
    }

    private fun typesByPlaceholder(bindings: List<Int>, types: List<String>): Map<Int, List<String>> =
        bindings.zip(types).groupBy({ it.first }, { it.second }).mapValues { (_, values) -> values.distinct() }

    private fun describe(sql: String): Pair<List<String>, List<String>> {
        val query = executor.createQuery(sql, true, true).query
        val handler = object : ResultHandlerBase() {
            var fields: Array<Field> = emptyArray()

            override fun handleWarning(warning: SQLWarning) = Unit

            override fun handleResultRows(fromQuery: Query, fields: Array<Field>, tuples: List<Tuple>, cursor: ResultCursor?) {
                // JDBC exposes the first result when a statement has several.
                if (this.fields.isEmpty()) this.fields = fields
            }
        }
        try {
            val parameters = query.createParameterList()
            executor.execute(
                query,
                parameters,
                handler,
                0,
                0,
                QueryExecutor.QUERY_DESCRIBE_ONLY or QueryExecutor.QUERY_SUPPRESS_BEGIN,
            )
            return parameters.typeOIDs.map(::typeName) to handler.fields.map { typeName(it.oid) }
        } finally {
            query.close()
        }
    }

    private fun typeName(oid: Int): String = checkNotNull(names[oid.toUInt().toLong()]) {
        "PostgreSQL returned a type with no catalog entry (OID ${oid.toUInt()})."
    }
}
