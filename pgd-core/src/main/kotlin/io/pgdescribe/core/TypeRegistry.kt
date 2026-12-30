package io.pgdescribe.core

/** A Postgres type resolved to Kotlin, plus how to read and write it over JDBC. */
internal sealed interface ResolvedType {
    val kotlin: String
    val imports: Set<String>
    /** JDBC type used when a nullable value is bound as SQL NULL. */
    val jdbcType: String
    /** Postgres scalar identity used when validating an explicit key association. */
    val compatibilityKey: String

    /** Expression producing the value of column [index] from `resultSet`. */
    fun read(index: Int, nullable: Boolean): String

    /**
     * Statement binding [name] at the 1-based [position] expression of [statement]. When
     * [nullable], [name] is a `T?` and a null binds SQL NULL.
     */
    fun bind(position: String, name: String, nullable: Boolean, statement: String): String

    /** Expression rendering [name] as a COPY text field, or null if unsupported. */
    fun copyExpression(name: String, nullable: Boolean): String? = "pgdCopyText($name)"
}

internal class ScalarType(private val type: SqlType) : ResolvedType {
    override val kotlin: String get() = type.kotlin
    override val imports: Set<String> get() = setOfNotNull(type.import)
    override val jdbcType: String get() = type.jdbcType
    override val compatibilityKey: String get() =
        "${type.kotlin}:${type.access}:${type.accessor}:${type.jdbcType}:${type.import.orEmpty()}"

    override fun read(index: Int, nullable: Boolean): String = when (type.access) {
        Access.PRIMITIVE -> {
            val call = "resultSet.get${type.accessor}($index)"
            if (nullable) "$call.takeUnless { resultSet.wasNull() }" else call
        }

        Access.REFERENCE -> {
            val call = "resultSet.get${type.accessor}($index)"
            if (nullable) call else "checkNotNull($call)"
        }

        Access.OBJECT -> {
            val call = "resultSet.getObject($index, ${type.kotlin}::class.java)"
            if (nullable) call else "checkNotNull($call)"
        }
    }

    override fun bind(position: String, name: String, nullable: Boolean, statement: String): String {
        val value = when (type.access) {
            Access.OBJECT -> "$statement.setObject($position, $name)"
            else -> "$statement.set${type.accessor}($position, $name)"
        }
        return if (nullable) "if ($name == null) $statement.setNull($position, Types.${type.jdbcType}) else $value" else value
    }

    /** How an element of this type is recovered from an untyped array slot. */
    fun fromArrayElement(expression: String): String = "$expression as ${type.kotlin}?"
}

internal class EnumType(
    val postgresName: String,
    override val kotlin: String,
    val labels: List<String>,
) : ResolvedType {
    override val imports: Set<String> get() = setOf("java.sql.Types")
    override val jdbcType: String get() = "OTHER"
    override val compatibilityKey: String get() = "enum:$postgresName"

    override fun read(index: Int, nullable: Boolean): String {
        val call = "resultSet.getString($index)"
        return if (nullable) {
            "$call?.let { $kotlin.fromLabel(it) }"
        } else {
            "$kotlin.fromLabel(checkNotNull($call))"
        }
    }

    // Sending the label as an untyped value lets Postgres coerce it to the enum,
    // whether or not the query casts the placeholder.
    override fun bind(position: String, name: String, nullable: Boolean, statement: String): String =
        "$statement.setObject($position, $name${if (nullable) "?" else ""}.label, Types.OTHER)"

    fun fromArrayElement(expression: String): String =
        "($expression as String?)?.let { $kotlin.fromLabel(it) }"

    override fun copyExpression(name: String, nullable: Boolean): String =
        if (nullable) "pgdCopyText($name?.label)" else "pgdCopyText($name.label)"

    /** Kotlin entry name for each label, in declaration order. */
    fun entries(): List<Pair<String, String>> = labels.map { Naming.enumEntry(it) to it }
}

internal class ArrayType(
    private val elementPostgresName: String,
    val element: ResolvedType,
) : ResolvedType {
    // Postgres arrays may contain NULL in any slot, independently of whether the
    // column itself is nullable, so elements are always optional.
    override val kotlin: String get() = "List<${element.kotlin}?>"
    override val imports: Set<String> get() = element.imports
    override val jdbcType: String get() = "ARRAY"
    override val compatibilityKey: String get() = "array:$elementPostgresName:${element.compatibilityKey}"

    override fun read(index: Int, nullable: Boolean): String {
        val each = when (element) {
            is EnumType -> element.fromArrayElement("it")
            is ScalarType -> element.fromArrayElement("it")
            else -> "it as ${element.kotlin}?"
        }
        val body = "{ array -> (array.array as Array<*>).map { $each } }"
        return if (nullable) {
            "resultSet.getArray($index)?.let $body"
        } else {
            "checkNotNull(resultSet.getArray($index)).let $body"
        }
    }

    override fun bind(position: String, name: String, nullable: Boolean, statement: String): String {
        val values = if (element is EnumType) "$name.map { it?.label }" else name
        val value = "$statement.setArray($position, createArrayOf(\"$elementPostgresName\", $values.toTypedArray()))"
        return if (nullable) "if ($name == null) $statement.setNull($position, Types.ARRAY) else $value" else value
    }

    // COPY text format would need array-literal quoting rules of its own.
    override fun copyExpression(name: String, nullable: Boolean): String? = null
}

/** A generated, schema-specific inline wrapper around a supported key column. */
internal class KeyType(
    val schema: String,
    val table: String,
    val column: String,
    override val kotlin: String,
    val underlying: ResolvedType,
) : ResolvedType {
    override val imports: Set<String> get() = underlying.imports
    override val jdbcType: String get() = underlying.jdbcType
    override val compatibilityKey: String get() = underlying.compatibilityKey

    override fun read(index: Int, nullable: Boolean): String {
        val value = underlying.read(index, nullable)
        return if (nullable) {
            "$value?.let { $kotlin(it) }"
        } else {
            "$kotlin($value)"
        }
    }

    override fun bind(position: String, name: String, nullable: Boolean, statement: String): String {
        val value = underlying.bind(position, "$name.value", nullable = false, statement = statement)
        return if (nullable) {
            "if ($name == null) $statement.setNull($position, Types.$jdbcType) else $value"
        } else {
            value
        }
    }

    override fun copyExpression(name: String, nullable: Boolean): String? =
        underlying.copyExpression(if (nullable) "$name?.value" else "$name.value", nullable)
}

/**
 * Resolves Postgres type names against the live catalog: user aliases first,
 * then built-in scalars, then domains (to their base type), enums and arrays.
 *
 * Enums are memoised so the same Kotlin class is shared by every query that
 * mentions the type, and [usedEnums] reports exactly the ones generation must
 * emit.
 */
internal class TypeRegistry(
    private val catalog: PgCatalog,
    private val aliases: Map<String, String>,
) {
    private val domains = catalog.domains.associateBy { it.name.lowercase() }
    private val arrays = catalog.arrays.associate { it.name.lowercase() to it.elementType }
    private val enums = catalog.enums.associateBy { it.name.lowercase() }
    private val resolvedEnums = linkedMapOf<String, EnumType>()

    /** Enums actually referenced by the queries, in first-use order. */
    val usedEnums: List<EnumType> get() = resolvedEnums.values.toList()

    /** Enum names that collide once mapped to Kotlin, or whose labels collide. */
    val enumProblems: MutableList<String> = mutableListOf()

    /** Generated key types whose Kotlin names collide. */
    val keyProblems: MutableList<String> = mutableListOf()

    /** One wrapper for every supported single-column primary key, in catalog order. */
    val keyTypes: List<KeyType> by lazy(::buildKeyTypes)

    private data class KeyColumn(val schema: String, val table: String, val column: String)
    private val keyColumns: Map<KeyColumn, KeyType> by lazy(::buildKeyColumns)

    /** Resolve a direct query result column, or null when pgjdbc cannot identify it uniquely. */
    fun keyForColumn(schema: String?, table: String?, column: String?): KeyType? {
        if (table == null || column == null) return null
        if (schema != null) return keyColumns[KeyColumn(schema, table, column)]
        return keyColumns.entries
            .filter { it.key.table == table && it.key.column == column }
            .singleOrNull()?.value
    }

    /** Resolve an explicit `table.column` or `schema.table.column` annotation. */
    fun keyForReference(reference: String): KeyType? {
        val parts = reference.split('.')
        val schema: String?
        val table: String
        val column: String
        when (parts.size) {
            2 -> {
                schema = null
                table = parts[0]
                column = parts[1]
            }
            3 -> {
                schema = parts[0]
                table = parts[1]
                column = parts[2]
            }
            else -> return null
        }
        return keyForColumn(schema, table, column)
    }

    /** The annotation supplies identity; this only checks that its JDBC payload fits. */
    fun accepts(postgresType: String?, key: KeyType): Boolean {
        val actual = resolve(postgresType) ?: return false
        return actual.compatibilityKey == key.underlying.compatibilityKey
    }

    fun resolve(postgresType: String?): ResolvedType? {
        if (postgresType == null) return null
        return resolve(postgresType, mutableSetOf())
    }

    private fun buildKeyTypes(): List<KeyType> {
        val keys = catalog.tables
            .filter { it.primaryKey.size == 1 }
            .mapNotNull { table ->
                val columnName = table.primaryKey.single()
                val column = table.columns.singleOrNull { it.name == columnName } ?: return@mapNotNull null
                val underlying = resolve(column.type) ?: return@mapNotNull null
                val schemaPrefix = if (table.schema == "public") "" else keyNamePart(table.schema)
                val name = schemaPrefix + keyNamePart(table.name) + keyNamePart(column.name)
                KeyType(table.schema, table.name, column.name, name, underlying)
            }
            .sortedWith(compareBy({ it.schema }, { it.table }, { it.column }))

        keys.groupBy { it.kotlin }.filterValues { it.size > 1 }.toSortedMap().forEach { (name, collisions) ->
            val columns = collisions.joinToString { "${it.schema}.${it.table}.${it.column}" }
            keyProblems += "Key columns $columns all become Kotlin value class '$name'."
        }
        return keys.distinctBy { it.kotlin }
    }

    private fun keyNamePart(raw: String): String = Naming.upperCamel(
        raw.map { if (it.isLetterOrDigit() || it == '_') it else '_' }.joinToString(""),
    )

    private fun buildKeyColumns(): Map<KeyColumn, KeyType> {
        val primaryKeys = keyTypes.associateBy { KeyColumn(it.schema, it.table, it.column) }
        val result = primaryKeys.toMutableMap()
        for (table in catalog.tables) {
            for (foreignKey in table.foreignKeys) {
                if (foreignKey.columns.size != 1 || foreignKey.targetColumns.size != 1) continue
                val target = qualifiedParts(foreignKey.targetTable) ?: continue
                val targetKey = primaryKeys[KeyColumn(target.first, target.second, foreignKey.targetColumns.single())]
                    ?: continue
                result[KeyColumn(table.schema, table.name, foreignKey.columns.single())] = targetKey
            }
        }
        return result
    }

    private fun qualifiedParts(name: String): Pair<String, String>? {
        val parts = name.split('.')
        return when (parts.size) {
            1 -> "public" to parts.single()
            2 -> parts[0] to parts[1]
            else -> null
        }
    }

    private fun resolve(name: String, seen: MutableSet<String>): ResolvedType? {
        val key = name.lowercase()
        if (!seen.add(key)) return null

        aliases[key]?.let { return resolve(it, seen) }
        TypeMapper.builtin(key)?.let { return ScalarType(it) }
        domains[key]?.let { return resolve(it.baseType, seen) }
        enums[key]?.let { return enumType(it) }
        arrays[key]?.let { elementName ->
            val element = resolve(elementName, seen) ?: return null
            // Nested arrays would need a second unwrap; not supported.
            if (element is ArrayType) return null
            return ArrayType(elementName, element)
        }
        return null
    }

    private fun enumType(enum: PgEnum): EnumType = resolvedEnums.getOrPut(enum.name.lowercase()) {
        val kotlinName = Naming.upperCamel(enum.name)
        val clash = resolvedEnums.values.firstOrNull { it.kotlin == kotlinName }
        if (clash != null) {
            enumProblems += "Postgres enums '${clash.postgresName}' and '${enum.name}' both " +
                "become Kotlin class '$kotlinName'."
        }
        val entries = enum.labels.map { Naming.enumEntry(it) }
        entries.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach { duplicate ->
            enumProblems += "Enum '${enum.name}' has labels that both become entry '$duplicate'."
        }
        EnumType(enum.name, kotlinName, enum.labels)
    }
}
