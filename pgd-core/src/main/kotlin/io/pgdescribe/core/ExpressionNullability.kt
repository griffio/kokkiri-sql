package io.pgdescribe.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Result columns whose *expression* cannot be NULL, whatever the data.
 *
 * pgjdbc reports nothing about a column that is not a straight passthrough
 * from a base column — an aggregate, an `EXISTS`, a subquery — so without this
 * every such column is nullable and needs a hand-written `-- notnull:`. Some of
 * them are non-null by definition in SQL, and the parse tree says which:
 *
 * - a catalog-confirmed built-in `count(...)` without `OVER`, which counts
 *   zero rows as 0, not NULL;
 * - `EXISTS (...)`, `ARRAY(...)`, `IS [NOT] NULL` and `IS [NOT] TRUE`-style tests;
 * - a scalar subquery whose only target is `count(...)` and which has no
 *   `GROUP BY`, `HAVING`, `LIMIT` or `OFFSET`, so it always yields one row;
 * - a non-NULL literal;
 * - `COALESCE` with at least one argument proven here;
 * - `+`, `-` and `*` over operands proven here when catalog resolution confirms
 *   the built-in strict operator; casts are left unproven without type-level
 *   evidence that the selected cast cannot return NULL;
 * - a column of a CTE or subquery that is not on the nullable side of an
 *   outer join, nor grouped by `ROLLUP`/`CUBE`/`GROUPING SETS`, whose own
 *   expression is proven here;
 * - built-in `string_agg` (text or bytea) or `array_agg` over a direct NOT NULL
 *   base-table column in an ordinary, nonempty GROUP BY. FILTER and grouping
 *   sets invalidate that guarantee.
 *
 * Anything else is "not proven", never "nullable": the caller falls back to
 * the catalog and the outer-join rule, so this can only remove a `?`.
 *
 * Proofs are positional against the RowDescription, so a target list
 * containing `*` — whose expansion the parse tree cannot see — or a set
 * operation is not analysed at all.
 */
internal object ExpressionNullability {

    private const val MAX_DEPTH = 32
    private val ARITHMETIC = setOf("+", "-", "*")

    /**
     * The proofs by 1-based result position, and how many result
     * columns the target list describes; null when it cannot be matched
     * positionally.
     */
    fun analyze(
        statement: JsonObject,
        catalog: NullabilityCatalog? = null,
    ): Pair<Map<Int, String>, Int>? {
        val select = statement.node("SelectStmt") ?: return null
        val targets = select.plainTargets() ?: return null
        val scope = Scope.of(select, emptyMap(), catalog)
        val proven = targets.mapIndexedNotNull { index, target ->
            target["val"]?.let { scope.proof(it, 0) }?.let { index + 1 to it }
        }.toMap()
        return proven to targets.size
    }

    /** Where a qualified column reference reads from. */
    private class Source(
        /** The CTE or subquery body; null for a table, view or function. */
        val select: JsonObject?,
        /** On the nullable side of an outer join in this scope. */
        val nullable: Boolean,
        val ctes: Map<String, JsonObject>,
        /** Set only for a direct RangeVar that is not a CTE reference. */
        val schema: String? = null,
        val relation: String? = null,
        /** A range-table column alias changes the names we would need to look up. */
        val hasColumnAliases: Boolean = false,
    )

    /** One `SELECT`'s view of the names it can resolve. */
    private class Scope(
        /** Range entries by alias, or by name when unaliased. Null marks a name used twice. */
        private val from: Map<String, Source?>,
        private val groupingSets: Boolean,
        private val ordinaryNonemptyGroupBy: Boolean,
        private val catalog: NullabilityCatalog?,
    ) {

        fun proof(element: JsonElement, depth: Int): String? {
            if (depth > MAX_DEPTH) return null
            val (kind, node) = (element as? JsonObject)?.single() ?: return null
            return when (kind) {
                "A_Const" -> if (node.flag("isnull") != true) "The value is a non-NULL literal." else null
                "FuncCall" -> when {
                    isCount(node, catalog) -> "count(...) returns zero when it counts no rows."
                    provesStringAgg(node) -> "Built-in string_agg receives a NOT NULL base-table text column in an ordinary nonempty GROUP BY, so every group contributes a non-NULL value."
                    provesArrayAgg(node) -> "Built-in array_agg receives a NOT NULL base-table column in an ordinary nonempty GROUP BY, so every group contributes at least one value."
                    else -> null
                }
                "NullTest", "BooleanTest" -> "The test always returns TRUE or FALSE."
                "SubLink" -> when (node.text("subLinkType")) {
                    "EXISTS_SUBLINK" -> "EXISTS always returns TRUE or FALSE."
                    "ARRAY_SUBLINK" -> "ARRAY(...) returns an empty array when its subquery has no rows."
                    "EXPR_SUBLINK" -> if (isCountSubquery(node["subselect"], catalog)) {
                        "The scalar count subquery always returns a single row with a non-NULL count."
                    } else null
                    // ANY, ALL and row comparisons yield NULL when a NULL is compared.
                    else -> null
                }

                "CoalesceExpr" -> if (node.list("args").any { proof(it, depth + 1) != null }) {
                    "COALESCE has an argument proven non-NULL."
                } else null
                "CaseExpr" -> {
                    val branches = node.list("args").all { branch ->
                        (branch as? JsonObject)?.node("CaseWhen")?.get("result")?.let {
                            proof(it, depth + 1) != null
                        } == true
                    }
                    val otherwise = node["defresult"]
                    if (branches && otherwise != null && proof(otherwise, depth + 1) != null) {
                        "Every CASE result, including ELSE, is proven non-NULL."
                    } else null
                }
                "A_Expr" -> {
                    val operatorNames = node.list("name").map { it.string() ?: return null }
                    val operator = operatorNames.lastOrNull()
                    val left = node["lexpr"]
                    val right = node["rexpr"]
                    val proven = node.text("kind") == "AEXPR_OP" &&
                        operator in ARITHMETIC &&
                        isBuiltinArithmeticOperator(operatorNames, catalog) &&
                        right != null && proof(right, depth + 1) != null &&
                        // A unary minus has no left operand.
                        (left == null || proof(left, depth + 1) != null)
                    if (proven) "The operands of PostgreSQL's built-in $operator operator are proven non-NULL." else null
                }

                "ColumnRef" -> column(node, depth)
                else -> null
            }
        }

        private fun column(node: JsonObject, depth: Int): String? {
            // ROLLUP and friends null grouped columns in their subtotal rows.
            if (groupingSets) return null
            val fields = node.list("fields").map { it.string() ?: return null }
            val (source, name) = when (fields.size) {
                1 -> (from.values.singleOrNull() ?: return null) to fields[0]
                2 -> (from[fields[0]] ?: return null) to fields[1]
                else -> return null
            }
            if (source.nullable) return null
            val select = source.select
            if (select == null) {
                if (source.hasColumnAliases || source.relation == null || isRelationAmbiguous(source)) return null
                val base = catalog?.baseColumn(source.schema, source.relation, name) ?: return null
                return if (base.relationKind in setOf("r", "p") && base.notNull) {
                    "Base table column ${source.relation}.$name has a NOT NULL constraint and is not null-extended."
                } else null
            }
            val targets = select.plainTargets() ?: return null
            val target = targets.filter { outputName(it) == name }.singleOrNull() ?: return null
            val expression = target["val"] ?: return null
            return of(select, source.ctes, catalog).proof(expression, depth + 1)
        }

        /** Narrow aggregate proof with catalog-backed input and function resolution. */
        private fun provesStringAgg(node: JsonObject): Boolean {
            return groupedAggregateInput(node, "string_agg", expectedArgumentCount = 2) != null
        }

        private fun provesArrayAgg(node: JsonObject): Boolean =
            groupedAggregateInput(node, "array_agg", expectedArgumentCount = 1) != null

        private fun groupedAggregateInput(
            node: JsonObject,
            aggregateName: String,
            expectedArgumentCount: Int,
        ): NullabilityCatalog.BaseColumn? {
            val metadata = catalog ?: return null
            if (!ordinaryNonemptyGroupBy || node["over"] != null || node["agg_filter"] != null) return null
            val functionName = node.list("funcname").map { it.string() ?: return null }
            val args = node.list("args")
            if (args.size != expectedArgumentCount) return null
            val input = (args.firstOrNull() as? JsonObject)?.node("ColumnRef") ?: return null
            val direct = directBaseColumn(input) ?: return null
            if (direct.source.nullable || direct.source.hasColumnAliases || isRelationAmbiguous(direct.source)) return null
            val relation = direct.source.relation ?: return null
            val base = metadata.baseColumn(direct.source.schema, relation, direct.column) ?: return null
            if (base.relationKind !in setOf("r", "p") || !base.notNull) return null
            val inputType = if (aggregateName == "string_agg") {
                if (base.typeSchema != "pg_catalog" || base.typeName !in setOf("text", "bytea")) return null
                base.typeName
            } else null
            if (!isBuiltinAggregate(functionName, aggregateName, metadata, inputType)) return null
            return base
        }

        private data class DirectColumn(val source: Source, val column: String)

        private fun directBaseColumn(node: JsonObject): DirectColumn? {
            val fields = node.list("fields").map { it.string() ?: return null }
            val (source, column) = when (fields.size) {
                1 -> (from.values.singleOrNull() ?: return null) to fields[0]
                2 -> (from[fields[0]] ?: return null) to fields[1]
                else -> return null
            }
            if (source.select != null || source.relation == null) return null
            return DirectColumn(source, column)
        }

        /**
         * pgjdbc reports a base relation, not its range-table alias. Keep the
         * existing conservative rule when the same relation occurs on both
         * sides of an outer join, since that metadata cannot identify the arm.
         */
        private fun isRelationAmbiguous(source: Source): Boolean = from.values
            .filterNotNull()
            .any { it !== source && it.relation == source.relation && (it.nullable || source.nullable) }

        companion object {
            fun of(
                select: JsonObject,
                outerCtes: Map<String, JsonObject>,
                catalog: NullabilityCatalog?,
            ): Scope {
                val ctes = HashMap(outerCtes)
                select.node("withClause")?.list("ctes")?.forEach { cte ->
                    val (kind, node) = (cte as? JsonObject)?.single() ?: return@forEach
                    if (kind != "CommonTableExpr") return@forEach
                    val name = node.text("ctename") ?: return@forEach
                    // A data-modifying CTE has no SELECT to look into.
                    val body = node.node("ctequery")?.node("SelectStmt")
                    if (body != null) ctes[name] = body else ctes.remove(name)
                }

                val from = HashMap<String, Source?>()
                fun register(name: String, source: Source) {
                    from[name] = if (name in from) null else source
                }

                fun collect(element: JsonElement, nullable: Boolean) {
                    val (kind, node) = (element as? JsonObject)?.single() ?: return
                    when (kind) {
                        "RangeVar" -> {
                            val relation = node.text("relname") ?: return
                            val name = node.node("alias")?.text("aliasname") ?: relation
                            val cte = if (node["schemaname"] == null) ctes[relation] else null
                            register(
                                name,
                                if (cte != null) Source(cte, nullable, ctes)
                                else Source(
                                    select = null,
                                    nullable = nullable,
                                    ctes = ctes,
                                    schema = node.text("schemaname"),
                                    relation = relation,
                                    hasColumnAliases = node.node("alias")?.list("colnames")?.isNotEmpty() == true,
                                ),
                            )
                        }

                        "RangeSubselect" -> {
                            val name = node.node("alias")?.text("aliasname") ?: return
                            register(name, Source(node.node("subquery")?.node("SelectStmt"), nullable, ctes))
                        }

                        "JoinExpr" -> {
                            val type = node.text("jointype")
                            node["larg"]?.let { collect(it, nullable || type == "JOIN_RIGHT" || type == "JOIN_FULL") }
                            node["rarg"]?.let { collect(it, nullable || type == "JOIN_LEFT" || type == "JOIN_FULL") }
                        }

                        else -> node.node("alias")?.text("aliasname")?.let { register(it, Source(null, nullable, ctes)) }
                    }
                }
                select.list("fromClause").forEach { collect(it, nullable = false) }

                val groupClause = select.list("groupClause")
                val groupingSets = groupClause.any(::containsGroupingSet)
                return Scope(
                    from = from,
                    groupingSets = groupingSets,
                    ordinaryNonemptyGroupBy = groupClause.isNotEmpty() && !groupingSets,
                    catalog = catalog,
                )
            }
        }
    }

    /** `count(...)` resolved to the built-in, as an aggregate rather than a window function. */
    private fun isCount(node: JsonObject, catalog: NullabilityCatalog?): Boolean {
        val name = node.list("funcname").map { it.string() ?: return false }
        return node["over"] == null && isBuiltinAggregate(name, "count", catalog)
    }

    /** Qualified pg_catalog names cannot be captured by a search-path overload. */
    private fun isBuiltinAggregate(
        functionName: List<String>,
        name: String,
        catalog: NullabilityCatalog?,
        inputTypeName: String? = null,
    ): Boolean = if (name == "string_agg") {
        catalog?.isUnambiguousBuiltinAggregate(functionName, name, inputTypeName) == true
    } else {
        functionName == listOf("pg_catalog", name) ||
            catalog?.isUnambiguousBuiltinAggregate(functionName, name, inputTypeName) == true
    }

    /** `(SELECT count(...) FROM ...)`: an ungrouped aggregate, so exactly one row. */
    private fun isCountSubquery(element: JsonElement?, catalog: NullabilityCatalog?): Boolean {
        val select = (element as? JsonObject)?.node("SelectStmt") ?: return false
        val target = select.plainTargets()?.singleOrNull() ?: return false
        val oneRow = listOf("groupClause", "havingClause", "limitCount", "limitOffset").none { it in select }
        val value = (target["val"] as? JsonObject)?.single() ?: return false
        return oneRow && value.first == "FuncCall" && isCount(value.second, catalog)
    }

    private fun isBuiltinArithmeticOperator(
        operatorName: List<String>,
        catalog: NullabilityCatalog?,
    ): Boolean = operatorName.size == 2 && operatorName[0] == "pg_catalog" ||
        catalog?.isUnambiguousBuiltinArithmeticOperator(operatorName) == true

    private fun unwrapCasts(element: JsonElement?): Pair<String, JsonObject>? {
        var current = (element as? JsonObject)?.single() ?: return null
        while (current.first == "TypeCast") {
            current = (current.second["arg"] as? JsonObject)?.single() ?: return null
        }
        return current
    }

    /** The column name Postgres gives a target, for the shapes worth resolving. */
    private fun outputName(target: JsonObject): String? {
        target.text("name")?.let { return it }
        var (kind, node) = (target["val"] as? JsonObject)?.single() ?: return null
        while (kind == "TypeCast") {
            val arg = (node["arg"] as? JsonObject)?.single() ?: return null
            kind = arg.first
            node = arg.second
        }
        return when (kind) {
            "ColumnRef" -> node.list("fields").lastOrNull()?.string()
            "FuncCall" -> node.list("funcname").lastOrNull()?.string()
            "CoalesceExpr" -> "coalesce"
            "SubLink" -> when (node.text("subLinkType")) {
                "EXISTS_SUBLINK" -> "exists"
                "ARRAY_SUBLINK" -> "array"
                else -> null
            }

            else -> null
        }
    }

    /**
     * The `ResTarget`s of a SELECT that is neither a set operation nor VALUES,
     * and whose target list has no `*`; null otherwise.
     */
    private fun JsonObject.plainTargets(): List<JsonObject>? {
        val op = text("op")
        if (op != null && op != "SETOP_NONE") return null
        val targets = list("targetList").map { element ->
            val (kind, node) = (element as? JsonObject)?.single() ?: return null
            if (kind != "ResTarget") return null
            node
        }
        if (targets.isEmpty() || targets.any { containsStar(it) }) return null
        return targets
    }

    private fun containsStar(element: JsonElement): Boolean = when (element) {
        is JsonObject -> "A_Star" in element || element.values.any(::containsStar)
        is JsonArray -> element.any(::containsStar)
        else -> false
    }

    private fun containsGroupingSet(element: JsonElement): Boolean = when (element) {
        is JsonObject -> "GroupingSet" in element || element.values.any(::containsGroupingSet)
        is JsonArray -> element.any(::containsGroupingSet)
        else -> false
    }

    /** A `{"NodeName": {...}}` wrapper, unwrapped. */
    private fun JsonObject.single(): Pair<String, JsonObject>? {
        val entry = entries.singleOrNull() ?: return null
        return entry.key to (entry.value as? JsonObject ?: return null)
    }

    private fun JsonObject.node(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.list(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    private fun JsonObject.text(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.content }.getOrNull()

    private fun JsonObject.flag(key: String): Boolean? =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()

    /** The value of a `{"String": {"sval": ...}}` node. */
    private fun JsonElement.string(): String? = (this as? JsonObject)?.node("String")?.text("sval")
}
