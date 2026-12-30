package io.pgdescribe.core

import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension

public data class GeneratedFile(
    /** Path relative to the output directory, including the package directories. */
    val relativePath: String,
    val contents: String,
)

public data class CodeGenConfig(
    val packageName: String = PgdConfig.DEFAULT_PACKAGE,
    /** Postgres type name to another Postgres type name, from `pgd.toml`. */
    val typeAliases: Map<String, String> = emptyMap(),
    val visibility: GeneratedVisibility = GeneratedVisibility.PUBLIC,
)

internal data class Param(
    val name: String,
    val type: ResolvedType,
    /** The `$n` this parameter corresponds to. */
    val index: Int,
    /** Declared `name?`, so the Kotlin type is optional and null binds SQL NULL. */
    val nullable: Boolean = false,
) {
    val kotlinType: String get() = type.kotlin + if (nullable) "?" else ""
}

internal data class Column(
    val property: String,
    val type: ResolvedType,
    val nullable: Boolean,
    val index: Int,
) {
    val kotlinType: String get() = type.kotlin + if (nullable) "?" else ""
}

internal data class KotlinQuery(val params: List<Param>, val columns: List<Column>, val signatures: List<String>)

internal data class GeneratedKotlin(
    val files: List<GeneratedFile>,
    val diagnostics: List<Diagnostic>,
    val queries: Map<String, KotlinQuery>,
)

/**
 * Emits the most boring JDBC code possible: `PreparedStatement`, `ResultSet`,
 * data classes, extension functions on `java.sql.Connection`. No runtime
 * library, no driver abstraction, nothing to learn.
 */
internal object CodeGenerator {

    /** Where a generated signature stops fitting on one line. */
    private const val MAX_LINE = 100

    fun generate(
        queries: List<AnalyzedQuery>,
        config: CodeGenConfig,
        registry: TypeRegistry,
    ): GeneratedKotlin {
        val keyTypes = registry.keyTypes
        val files = mutableListOf<GeneratedFile>()
        val diagnostics = mutableListOf<Diagnostic>()
        val contracts = mutableMapOf<String, KotlinQuery>()
        val functions = mutableMapOf<String, ParsedQuery>()
        val outputs = mutableMapOf<String, ParsedQuery>()
        val classes = mutableMapOf<String, ParsedQuery>()

        fun addSupportFile(file: GeneratedFile, reason: String) {
            outputs[file.relativePath]?.let { query ->
                diagnostics += collision(
                    query,
                    Diagnostic.OUTPUT_PATH_COLLISION,
                    "Generated path '${file.relativePath}' is also used by $reason.",
                    hint = "Rename the SQL file to give it a distinct generated filename.",
                )
            }
            files += file
        }

        for ((source, statements) in queries.groupBy { it.query.file }.toSortedMap()) {
            val firstQuery = statements.first().query
            val path = kotlinPath(config, Naming.fileNameFor(source.nameWithoutExtension))
            outputs.putIfAbsent(path, firstQuery)?.let { first ->
                diagnostics += collision(
                    firstQuery,
                    Diagnostic.OUTPUT_PATH_COLLISION,
                    "Both SQL files generate '$path'.",
                    first,
                    hint = "Rename one SQL file to give it a distinct generated filename.",
                )
            }

            val constants = mutableMapOf<String, ParsedQuery>()
            val models = statements.mapNotNull { analyzed ->
                val query = analyzed.query
                val function = Naming.lowerCamel(query.name)
                val functionNames = if (query.batch) listOf(function, "${function}Batch") else listOf(function)
                for (name in functionNames) {
                    functions.putIfAbsent(name, query)?.let { first ->
                        diagnostics += collision(
                            query, Diagnostic.KOTLIN_NAME_COLLISION,
                            "Both queries generate a Kotlin function named '$name'.", first,
                        )
                    }
                }
                val constant = Naming.constantName(query.name)
                constants.putIfAbsent(constant, query)?.let { first ->
                    diagnostics += collision(
                        query, Diagnostic.KOTLIN_NAME_COLLISION,
                        "Both queries generate a Kotlin SQL constant named '$constant' in '$path'.", first,
                    )
                }

                val (model, problems) = modelOf(analyzed, registry, config)
                diagnostics += problems
                if (model != null) {
                    for (className in model.classNames) {
                        classes.putIfAbsent(className, query)?.let { first ->
                            diagnostics += collision(
                                query, Diagnostic.KOTLIN_NAME_COLLISION,
                                "Both queries generate a Kotlin class named '$className'.", first,
                            )
                        }
                    }
                    contracts[query.name] = model.contract
                }
                model
            }
            if (models.isNotEmpty()) files += generateFile(source, path, models, config)
        }

        val keyNames = keyTypes.mapTo(mutableSetOf()) { it.kotlin }
        for (key in keyTypes) {
            classes[key.kotlin]?.let { query ->
                diagnostics += collision(
                    query,
                    Diagnostic.KOTLIN_NAME_COLLISION,
                    "The query and key column '${key.schema}.${key.table}.${key.column}' both generate Kotlin class '${key.kotlin}'.",
                    hint = "Rename the query or table so the generated Kotlin declarations have distinct names.",
                )
            }
        }

        for (enum in registry.usedEnums) {
            classes[enum.kotlin]?.let { query ->
                diagnostics += collision(
                    query, Diagnostic.KOTLIN_NAME_COLLISION,
                    "The query and PostgreSQL enum '${enum.postgresName}' both generate Kotlin class '${enum.kotlin}'.",
                    hint = "Rename the query or map the enum in pgd.toml under [types].",
                )
            }
            if (enum.kotlin in keyNames) {
                val query = queries.firstOrNull()?.query
                diagnostics += if (query != null) {
                    collision(
                        query,
                        Diagnostic.KOTLIN_NAME_COLLISION,
                        "The PostgreSQL enum '${enum.postgresName}' and a generated key both use Kotlin class '${enum.kotlin}'.",
                        hint = "Rename the enum or table so the generated Kotlin declarations have distinct names.",
                    )
                } else {
                    Diagnostic(
                        severity = Severity.ERROR,
                        code = Diagnostic.KOTLIN_NAME_COLLISION,
                        file = "<schema>",
                        line = 1,
                        message = "The PostgreSQL enum '${enum.postgresName}' and a generated key both use Kotlin class '${enum.kotlin}'.",
                        hint = "Rename the enum or table so the generated Kotlin declarations have distinct names.",
                    )
                }
            }
        }
        generateKeys(keyTypes, config)?.let { addSupportFile(it, "the generated key definitions") }
        generateEnums(registry.usedEnums, config)?.let { addSupportFile(it, "the generated enum definitions") }
        if (queries.any { it.query.cardinality.isCopy }) {
            addSupportFile(generateCopySupport(config), "the generated COPY support")
        }
        return GeneratedKotlin(files, diagnostics, contracts)
    }

    private fun collision(
        query: ParsedQuery,
        code: String,
        message: String,
        first: ParsedQuery? = null,
        hint: String = "Rename one query so its generated Kotlin name is distinct.",
    ): Diagnostic = Diagnostic(
        severity = Severity.ERROR,
        code = code,
        file = query.file.toString(),
        line = query.headerLine,
        query = query.name,
        message = message,
        detail = first?.let { "Conflicts with '${it.name}' at ${it.file}:${it.headerLine}." },
        hint = hint,
    )

    private fun generateFile(source: Path, path: String, models: List<Model>, config: CodeGenConfig): GeneratedFile {
        val imports = sortedSetOf("java.sql.Connection")
        models.forEach { imports += it.imports }

        val out = StringBuilder()
        appendFileHeader(out, "Generated by pgd from ${source.fileName}. Do not edit.", config.packageName)
        out.append('\n')
        imports.forEach { out.append("import $it\n") }
        out.append('\n')

        models.forEachIndexed { index, model ->
            if (index > 0) out.append('\n')
            out.append(model.text)
        }

        return GeneratedFile(path, out.toString())
    }

    private fun kotlinPath(config: CodeGenConfig, fileName: String): String =
        "${config.packageName.replace('.', '/')}/$fileName"

    /**
     * The COPY text encoder, emitted once per package when any `:copy` query
     * exists. A generated helper rather than a runtime library, so the promise
     * of no pgd dependency at runtime still holds.
     */
    private fun generateCopySupport(config: CodeGenConfig): GeneratedFile {
        val body = StringBuilder()
        appendFileHeader(body, "Generated by pgd. Do not edit.", config.packageName)
        body.append('\n')
        body.append(
            """
            |/**
            | * Renders one value as a field in COPY text format.
            | *
            | * NULL is the two-character sequence \N, and backslash, tab, newline
            | * and carriage return are escaped so they cannot end the field or the
            | * row early.
            | */
            |internal fun pgdCopyText(value: Any?): String = when (value) {
            |    null -> "\\N"
            |    is Boolean -> if (value) "t" else "f"
            |    is ByteArray -> "\\\\x" + value.joinToString("") { "%02x".format(it) }
            |    else -> value.toString()
            |        .replace("\\", "\\\\")
            |        .replace("\t", "\\t")
            |        .replace("\n", "\\n")
            |        .replace("\r", "\\r")
            |}
            |
            """.trimMargin(),
        )
        return GeneratedFile(kotlinPath(config, "PgdCopy.kt"), body.toString())
    }

    /** One file holding every enum the generated queries actually reference. */
    private fun generateEnums(enums: List<EnumType>, config: CodeGenConfig): GeneratedFile? {
        if (enums.isEmpty()) return null
        val out = StringBuilder()
        appendFileHeader(out, "Generated by pgd. Do not edit.", config.packageName)
        enums.sortedBy { it.kotlin }.forEach { enum ->
            out.append(
                "\n${visibilityModifier(config.visibility)}enum class ${enum.kotlin}(val label: String) {\n",
            )
            enum.entries().forEach { (entry, label) -> out.append("    $entry(\"$label\"),\n") }
            out.append("    ;\n\n")
            out.append("    companion object {\n")
            out.append("        fun fromLabel(label: String): ${enum.kotlin} =\n")
            out.append("            entries.firstOrNull { it.label == label }\n")
            out.append(
                "                ?: error(\"'\$label' is not a value of Postgres enum " +
                    "${enum.postgresName}\")\n",
            )
            out.append("    }\n")
            out.append("}\n")
        }
        return GeneratedFile(kotlinPath(config, "Enums.kt"), out.toString())
    }

    /** All supported single-column primary key wrappers live in one package-level file. */
    private fun generateKeys(keys: List<KeyType>, config: CodeGenConfig): GeneratedFile? {
        if (keys.isEmpty()) return null
        val imports = keys.flatMapTo(sortedSetOf()) { it.imports - "java.sql.Types" }
        val out = StringBuilder()
        appendFileHeader(out, "Generated by pgd. Do not edit.", config.packageName)
        if (imports.isNotEmpty()) {
            out.append('\n')
            imports.forEach { out.append("import $it\n") }
        }
        val visibility = if (config.visibility == GeneratedVisibility.INTERNAL) "internal" else "public"
        keys.forEach { key ->
            out.append("\n@JvmInline\n")
            out.append("$visibility value class ${key.kotlin}($visibility val value: ${key.underlying.kotlin})\n")
        }
        return GeneratedFile(kotlinPath(config, "Keys.kt"), out.toString())
    }

    private fun visibilityModifier(visibility: GeneratedVisibility): String =
        if (visibility == GeneratedVisibility.INTERNAL) "internal " else ""

    private fun appendFileHeader(out: StringBuilder, generatedComment: String, packageName: String) {
        out.append("// $generatedComment\n")
        out.append("@file:Suppress(\"REDUNDANT_VISIBILITY_MODIFIER\")\n")
        out.append("package $packageName\n")
    }

    private class Model(val text: String, val imports: Set<String>, val classNames: List<String>, val contract: KotlinQuery)

    private fun modelOf(
        analyzed: AnalyzedQuery,
        registry: TypeRegistry,
        config: CodeGenConfig,
    ): Pair<Model?, List<Diagnostic>> {
        val query = analyzed.query
        val diagnostics = mutableListOf<Diagnostic>()

        val params = resolveParams(analyzed.params, query, registry, diagnostics)
        val filter = analyzed.filter?.let { filter ->
            val predicates = filter.predicates.map { predicate ->
                val name = Naming.propertyName(predicate.predicate.name)
                if (name in setOf("equals", "hashCode", "toString")) {
                    diagnostics += collision(
                        query, Diagnostic.KOTLIN_NAME_COLLISION,
                        "Predicate factory '$name' conflicts with a Kotlin member.",
                        hint = "Rename the predicate.",
                    ).copy(line = predicate.predicate.line)
                }
                val resolved = resolveParams(predicate.params, query, registry, diagnostics, predicate.predicate)
                KotlinPredicate(predicate, name, resolved)
            }
            diagnostics += duplicates(predicates.map { it.factory }) { name ->
                collision(query, Diagnostic.KOTLIN_NAME_COLLISION, "Two predicates generate a factory named '$name'.",
                    hint = "Give each predicate a distinct name.")
            }
            FilterModel(filter, Naming.upperCamel(query.name) + "Filter", freeName("filter", params), predicates)
        }

        val columns = analyzed.columns.map { info ->
            val key = registry.keyForColumn(info.baseSchema, info.baseTable, info.baseColumn)
            val type = if (key != null && registry.accepts(info.typeName, key)) {
                key
            } else {
                registry.resolve(info.typeName)
            }
            if (type == null) {
                diagnostics += TypeMapper.unmapped(info.typeName, query, "column '${info.label}'")
                return@map null
            }
            Column(
                property = Naming.propertyName(info.label),
                type = type,
                nullable = info.nullable,
                index = info.index,
            )
        }

        diagnostics += duplicates(columns.filterNotNull().map { it.property }) { name ->
            Diagnostic(
                severity = Severity.ERROR,
                code = Diagnostic.DUPLICATE_COLUMN_LABEL,
                file = query.file.toString(),
                line = query.headerLine,
                query = query.name,
                message = "Query '${query.name}' returns two columns that both become '$name'.",
                hint = "Alias one of them, e.g. `SELECT u.id AS user_id, o.id AS order_id`.",
            )
        }

        if (diagnostics.isNotEmpty()) return null to diagnostics
        val resolvedColumns = columns.filterNotNull()
        if (query.cardinality.isCopy) return emitCopy(analyzed, resolvedColumns, config)
        return emit(analyzed, params, resolvedColumns, filter, config.visibility) to diagnostics
    }

    private fun resolveParams(
        infos: List<ParamInfo>,
        query: ParsedQuery,
        registry: TypeRegistry,
        diagnostics: MutableList<Diagnostic>,
        predicate: ParsedPredicate? = null,
    ): List<Param> {
        val params = infos.mapNotNull { info ->
            val selector = info.name?.let { name -> predicate?.let { "${it.name}.$name" } ?: name }
            val annotation = selector?.let(query.keyParams::get)
            val key = annotation?.let(registry::keyForReference)
            if (annotation != null && key == null) {
                diagnostics += Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.KEY_TYPE,
                    file = query.file.toString(),
                    line = predicate?.line ?: query.headerLine,
                    query = query.name,
                    message = "Key parameter '$selector' refers to '$annotation', which is not a supported single-column primary key or foreign key.",
                    hint = "Point `-- key-param:` at a single-column primary key or a single-column foreign key that references one.",
                )
                return@mapNotNull null
            }
            if (key != null && !registry.accepts(info.typeName, key)) {
                diagnostics += Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.KEY_TYPE,
                    file = query.file.toString(),
                    line = predicate?.line ?: query.headerLine,
                    query = query.name,
                    message = "Key parameter '$selector' has Postgres type '${info.typeName}', which does not match '${key.schema}.${key.table}.${key.column}'.",
                    hint = "Use a placeholder whose Postgres type matches the annotated key column, or correct the `-- key-param:` annotation.",
                )
                return@mapNotNull null
            }
            val type = key ?: registry.resolve(info.typeName)
            if (type == null) {
                val subject = "parameter \$${info.index}" + (predicate?.let { " of predicate '${it.name}'" } ?: "")
                diagnostics += TypeMapper.unmapped(info.typeName, query, subject)
                    .copy(line = predicate?.line ?: query.headerLine)
                return@mapNotNull null
            }
            Param(Naming.propertyName(info.name ?: "param${info.index}"), type, info.index, info.nullable)
        }
        diagnostics += duplicates(params.map { it.name }) { name ->
            val subject = predicate?.let { "Predicate '${it.name}'" } ?: "Query '${query.name}'"
            Diagnostic(
                severity = Severity.ERROR,
                code = Diagnostic.DUPLICATE_PARAM_NAME,
                file = query.file.toString(),
                line = predicate?.line ?: query.headerLine,
                query = query.name,
                message = "$subject has two parameters named '$name'.",
                hint = "Give each parameter a distinct name.",
            )
        }
        return params
    }

    private fun duplicates(names: List<String>, build: (String) -> Diagnostic): List<Diagnostic> =
        names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.sorted().map(build)

    private class KotlinPredicate(val analyzed: AnalyzedPredicate, val factory: String, val params: List<Param>)

    private class FilterModel(
        val analyzed: AnalyzedFilter,
        val className: String,
        val parameterName: String,
        val predicates: List<KotlinPredicate>,
    ) {
        val parameter: String get() = "$parameterName: $className? = null"
    }

    private fun freeName(base: String, params: List<Param>): String =
        generateSequence(base) { it + "_" }.first { candidate -> params.none { it.name == candidate } }

    private fun emit(
        analyzed: AnalyzedQuery,
        params: List<Param>,
        columns: List<Column>,
        filter: FilterModel?,
        visibilityMode: GeneratedVisibility,
    ): Model {
        val query = analyzed.query
        val imports = mutableSetOf<String>()
        val allParams = params + filter?.predicates.orEmpty().flatMap { it.params }
        allParams.forEach { imports += it.type.imports }
        if (allParams.any { it.nullable }) imports += "java.sql.Types"
        if (filter != null) imports += "java.sql.PreparedStatement"
        columns.forEach { imports += it.type.imports }

        val rowClass = query.name + "Row"
        val scalar = columns.singleOrNull()
        // A single non-null column collapses to the value itself. A single
        // nullable column keeps its wrapper for `:one`, so "no row" stays
        // distinguishable from "the value was NULL".
        val useScalar = scalar != null &&
            (query.cardinality != Cardinality.ONE || !scalar.nullable)

        // Wherever there is a row class there is also a mapper overload, and the
        // mapper form is the one that does the work: the data class form
        // delegates to it. A consumer with their own class -- @Serializable,
        // internal, whatever -- builds it straight off the ResultSet instead of
        // paying for a generated row they immediately throw away, and their
        // mapper's parameter list is a compile-time contract against the query.
        val mapped = query.cardinality.expectsRows && columns.isNotEmpty() && !useScalar
        // A parameter named `mapper` would shadow it, so take the first free name.
        val mapper = freeName("mapper", params)
        val ctor = if (mapped) mapper else null

        val out = StringBuilder()

        if (filter != null) out.append(emitFilter(filter, visibilityMode))
        if (columns.isNotEmpty() && !useScalar) {
            out.append("${visibilityModifier(visibilityMode)}data class $rowClass(\n")
            columns.forEach { out.append("    val ${it.property}: ${it.kotlinType},\n") }
            out.append(")\n\n")
        }

        val constant = Naming.constantName(query.name)
        out.append(sqlConstant(constant, analyzed.jdbcSql))
        out.append("\n\n")

        val element = when {
            mapped -> "T"
            useScalar -> scalar.kotlinType
            else -> rowClass
        }
        val returnType = returnType(query.cardinality, element)

        out.append(kdoc(query))
        val name = Naming.lowerCamel(query.name)
        val arguments = params.map { "${it.name}: ${it.kotlinType}" } + listOfNotNull(filter?.parameter)
        val plainFunction =
            "${visibilityModifier(visibilityMode)}fun Connection.$name(${arguments.joinToString(", ")})"
        val function = if (mapped) {
            buildString {
                append("${visibilityModifier(visibilityMode)}fun <T : Any> Connection.$name(\n")
                arguments.forEach { append("    $it,\n") }
                append("    $mapper: (\n")
                columns.forEach { append("        ${it.property}: ${it.kotlinType},\n") }
                append("    ) -> T,\n")
                append(")")
            }
        } else {
            plainFunction
        }

        val binds = binds(analyzed.bindings, params, indent = 8) { it.name }

        when (query.cardinality) {
            Cardinality.EXEC, Cardinality.EXECROWS -> {
                val suffix = if (returnType == null) " {" else ": $returnType ="
                out.append("$function$suffix\n")
                out.append("    prepareStatement($constant).use { statement ->\n")
                out.append(binds)
                out.append(
                    if (returnType == null) {
                        "        statement.execute()\n    }\n}\n"
                    } else {
                        "        statement.executeUpdate()\n    }\n"
                    },
                )
            }

            Cardinality.MANY -> {
                out.append("$function: $returnType =\n")
                val statement = if (filter == null) "statement" else freeName("statement", params)
                if (filter == null) {
                    out.append("    prepareStatement($constant).use { statement ->\n")
                    out.append(binds)
                } else {
                    out.append(filteredStatement(filter, constant, analyzed.bindings, params, statement))
                }
                out.append("        $statement.executeQuery().use { resultSet ->\n")
                out.append("            val rows = ArrayList<$element>()\n")
                out.append("            while (resultSet.next()) {\n")
                out.append("                rows += ${construct(useScalar, ctor, rowClass, columns, indent = 16)}\n")
                out.append("            }\n")
                out.append("            rows\n")
                out.append("        }\n    }\n")
            }

            Cardinality.EXACTLYONE -> {
                out.append("$function: $returnType =\n")
                out.append("    prepareStatement($constant).use { statement ->\n")
                out.append(binds)
                out.append("        statement.executeQuery().use { resultSet ->\n")
                out.append("            check(resultSet.next()) {\n")
                out.append(
                    "                \"${query.name} is declared :exactlyone but matched no rows\"\n",
                )
                out.append("            }\n")
                out.append("            val row = ${construct(useScalar, ctor, rowClass, columns, indent = 12)}\n")
                out.append("            check(!resultSet.next()) {\n")
                out.append(
                    "                \"${query.name} is declared :exactlyone but matched more " +
                        "than one row\"\n",
                )
                out.append("            }\n")
                out.append("            row\n")
                out.append("        }\n    }\n")
            }

            Cardinality.COPY -> error("COPY is emitted separately")

            Cardinality.ONE -> {
                out.append("$function: $returnType =\n")
                out.append("    prepareStatement($constant).use { statement ->\n")
                out.append(binds)
                out.append("        statement.executeQuery().use { resultSet ->\n")
                out.append("            if (!resultSet.next()) {\n")
                out.append("                null\n")
                out.append("            } else {\n")
                out.append("                val row = ${construct(useScalar, ctor, rowClass, columns, indent = 16)}\n")
                out.append("                check(!resultSet.next()) {\n")
                out.append(
                    "                    \"${query.name} is declared :one but matched more than one row\"\n",
                )
                out.append("                }\n")
                out.append("                row\n")
                out.append("            }\n")
                out.append("        }\n    }\n")
            }
        }

        val primarySignature = if (mapped) {
            val rowReturnType = checkNotNull(returnType(query.cardinality, rowClass))
            "$plainFunction: $rowReturnType".also {
                out.append(delegate(name, arguments, params.map { it.name } + listOfNotNull(filter?.parameterName),
                    rowClass, it, rowReturnType, visibilityMode))
            }
        } else {
            "$plainFunction: ${returnType ?: "Unit"}"
        }
        val batchSignature = if (query.batch) {
            val elementType = params.singleOrNull()?.kotlinType ?: "${query.name}Params"
            val signature =
                "${visibilityModifier(visibilityMode)}fun Connection.${name}Batch(rows: Iterable<$elementType>): IntArray"
            signature.also {
                out.append(batch(analyzed, params, constant, it, visibilityMode))
            }
        } else null

        val className = when {
            mapped -> rowClass
            query.batch && params.size > 1 -> query.name + "Params"
            else -> null
        }
        val mapperSignature = if (mapped) "$function: $returnType" else null
        val factories = filter?.let {
            it.predicates.map { predicate ->
                "${filter.className}.${predicate.factory}(" +
                    predicate.params.joinToString(", ") { "${it.name}: ${it.kotlinType}" } + "): ${filter.className}"
            }
        }.orEmpty()
        val signatures = listOfNotNull(primarySignature, mapperSignature, batchSignature) + factories
        val contract = KotlinQuery(params, columns, signatures)
        return Model(out.toString(), imports, listOfNotNull(className, filter?.className), contract)
    }

    private fun returnType(cardinality: Cardinality, element: String): String? = when (cardinality) {
        Cardinality.EXEC -> null
        Cardinality.EXECROWS -> "Int"
        Cardinality.MANY -> "List<$element>"
        Cardinality.ONE -> "$element?"
        Cardinality.EXACTLYONE -> element
        Cardinality.COPY -> error("COPY is emitted separately")
    }

    private fun emitFilter(filter: FilterModel, visibilityMode: GeneratedVisibility): String = buildString {
        val type = filter.className
        append("/** A WHERE predicate for [${Naming.lowerCamel(type.removeSuffix("Filter"))}]. */\n")
        append("${visibilityModifier(visibilityMode)}class $type private constructor(\n")
        append("    internal val sql: String,\n")
        append("    internal val bind: Connection.(PreparedStatement, Int) -> Int,\n")
        append(") {\n")
        append("    infix fun and(other: $type): $type = combine(\"AND\", other)\n\n")
        append("    infix fun or(other: $type): $type = combine(\"OR\", other)\n\n")
        append("    private fun combine(operator: String, other: $type): $type =\n")
        append("        $type(\"(\$sql \$operator \${other.sql})\") { statement, start ->\n")
        append("            other.bind(this, statement, bind(this, statement, start))\n")
        append("        }\n\n")
        append("    companion object {\n")
        filter.predicates.forEachIndexed { index, predicate ->
            if (index > 0) append('\n')
            val params = predicate.params
            val arguments = params.joinToString(", ") { "${it.name}: ${it.kotlinType}" }
            val expression = escape(predicate.analyzed.jdbcSql)
            append("        fun ${predicate.factory}($arguments): $type =\n")
            val bindings = predicate.analyzed.bindings
            val statement = freeName("statement", params)
            val start = freeName("start", params)
            if (bindings.isEmpty()) {
                append("            $type(\"$expression\") { _, $start -> $start }\n")
            } else {
                append("            $type(\"$expression\") { $statement, $start ->\n")
                append(binds(bindings, params, 16, statement, { offset(start, it) }) { it.name })
                append("                $start + ${bindings.size}\n")
                append("            }\n")
            }
        }
        append("    }\n")
        append("}\n\n")
    }

    private fun filteredStatement(
        filter: FilterModel,
        constant: String,
        bindings: List<Int>,
        params: List<Param>,
        statement: String,
    ): String = buildString {
        val name = filter.parameterName
        val (slot, before) = filter.analyzed
        append("    prepareStatement(\n")
        append("        $name?.let { $constant.replaceRange(${slot.first}, ${slot.last + 1}, it.sql) } ?: $constant,\n")
        append("    ).use { $statement ->\n")
        append(binds(bindings.take(before), params, 8, statement) { it.name })
        val call = "$name?.bind?.invoke(this, $statement, ${before + 1})"
        val after = bindings.drop(before)
        if (after.isEmpty()) {
            append("        $call\n")
        } else {
            val next = freeName("nextPosition", params)
            append("        val $next = $call ?: ${before + 1}\n")
            append(binds(after, params, 8, statement, { offset(next, it) }) { it.name })
        }
    }

    private fun offset(start: String, offset: Int): String = if (offset == 0) start else "$start + $offset"

    /**
     * The convenience overload: same query, mapped into the generated row class.
     * It exists so the common call site stays short, and so `Row` is a worked
     * example of the shape a hand-written class has to match.
     */
    private fun delegate(
        name: String,
        parameters: List<String>,
        values: List<String>,
        rowClass: String,
        signature: String,
        returnType: String,
        visibilityMode: GeneratedVisibility,
    ): String {
        val arguments = (values + "::$rowClass").joinToString(", ")
        val header = "$signature ="
        return buildString {
            append("\n/** Maps each row to [$rowClass]. */\n")
            if (header.length <= MAX_LINE) {
                append("$header\n")
            } else {
                append("${visibilityModifier(visibilityMode)}fun Connection.$name(\n")
                parameters.forEach { append("    $it,\n") }
                append("): $returnType =\n")
            }
            val call = "    $name($arguments)"
            if (call.length <= MAX_LINE) {
                append("$call\n")
            } else {
                append("    $name(\n")
                values.forEach { append("        $it,\n") }
                append("        ::$rowClass,\n")
                append("    )\n")
            }
        }
    }

    /**
     * A second entry point that binds many rows through `addBatch`. Only for
     * statements with no result set, which is all JDBC batching supports.
     */
    private fun batch(
        analyzed: AnalyzedQuery,
        params: List<Param>,
        constant: String,
        signature: String,
        visibilityMode: GeneratedVisibility,
    ): String {
        val query = analyzed.query
        val single = params.singleOrNull()
        val paramsClass = query.name + "Params"
        return buildString {
            if (single == null) {
                append("\n${visibilityModifier(visibilityMode)}data class $paramsClass(\n")
                params.forEach { append("    val ${it.name}: ${it.kotlinType},\n") }
                append(")\n")
            }
            append("\n/** Batched form of [${Naming.lowerCamel(query.name)}]. */\n")
            append("$signature =\n")
            append("    prepareStatement($constant).use { statement ->\n")
            append("        for (row in rows) {\n")
            append(binds(analyzed.bindings, params, indent = 12) { if (single != null) "row" else "row.${it.name}" })
            append("            statement.addBatch()\n")
            append("        }\n")
            append("        statement.executeBatch()\n")
            append("    }\n")
        }
    }

    /**
     * Bulk load through `COPY ... FROM STDIN`, streamed rather than buffered, so
     * loading a large file does not mean holding it in memory.
     */
    private fun emitCopy(
        analyzed: AnalyzedQuery,
        columns: List<Column>,
        config: CodeGenConfig,
    ): Pair<Model?, List<Diagnostic>> {
        val query = analyzed.query
        val unsupported = columns.filter { it.type.copyExpression(it.property, it.nullable) == null }
        if (unsupported.isNotEmpty()) {
            return null to unsupported.map { column ->
                Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.COPY_FORM,
                    file = query.file.toString(),
                    line = query.headerLine,
                    query = query.name,
                    message = "Column '${column.property}' has a type pgd cannot write in COPY text format.",
                    hint = "Arrays are not supported by ${Cardinality.COPY.tag}. " +
                        "Use ${Cardinality.EXEC.tag} with `-- batch` instead.",
                )
            }
        }

        val imports = mutableSetOf("org.postgresql.PGConnection", "org.postgresql.copy.PGCopyOutputStream")
        columns.forEach { imports += it.type.imports }

        val rowClass = query.name + "Row"
        val constant = Naming.constantName(query.name)
        val function = Naming.lowerCamel(query.name)
        val signature = "${visibilityModifier(config.visibility)}fun Connection.$function(rows: Iterable<$rowClass>): Long"

        val out = StringBuilder()
        out.append("${visibilityModifier(config.visibility)}data class $rowClass(\n")
        columns.forEach { out.append("    val ${it.property}: ${it.kotlinType},\n") }
        out.append(")\n\n")
        out.append(sqlConstant(constant, analyzed.jdbcSql))
        out.append("\n\n")
        out.append(kdoc(query))
        out.append("$signature {\n")
        out.append("    val copy = PGCopyOutputStream(unwrap(PGConnection::class.java), $constant)\n")
        out.append("    try {\n")
        out.append("        val out = copy.bufferedWriter()\n")
        out.append("        for (row in rows) {\n")
        columns.forEachIndexed { index, column ->
            val value = column.type.copyExpression("row.${column.property}", column.nullable)
            out.append("            out.write($value)\n")
            val separator = if (index == columns.lastIndex) "\\n" else "\\t"
            out.append("            out.write(\"$separator\")\n")
        }
        out.append("        }\n")
        out.append("        out.flush()\n")
        // endCopy returns the row count; getHandledRowCount is unusable once the
        // stream has been closed, because close() releases the operation.
        out.append("        return copy.endCopy()\n")
        out.append("    } catch (e: Throwable) {\n")
        out.append("        // Leaving the connection mid-COPY would break every later statement.\n")
        out.append("        runCatching { copy.cancelCopy() }\n")
        out.append("        throw e\n")
        out.append("    }\n")
        out.append("}\n")

        return Model(out.toString(), imports, listOf(rowClass), KotlinQuery(emptyList(), columns, listOf(signature))) to emptyList()
    }

    private fun binds(
        bindings: List<Int>,
        params: List<Param>,
        indent: Int,
        statement: String = "statement",
        index: (Int) -> String = { (it + 1).toString() },
        name: (Param) -> String,
    ): String = bindings.mapIndexed { position, original ->
        val param = params.first { it.index == original }
        " ".repeat(indent) + param.type.bind(index(position), name(param), param.nullable, statement) + "\n"
    }.joinToString("")

    private fun construct(
        useScalar: Boolean,
        mapper: String?,
        rowClass: String,
        columns: List<Column>,
        indent: Int,
    ): String {
        if (useScalar) return read(columns.single())
        val pad = " ".repeat(indent + 4)
        return buildString {
            if (mapper == null) {
                append("$rowClass(\n")
                columns.forEach { append("$pad${it.property} = ${read(it)},\n") }
            } else {
                // Kotlin forbids named arguments when invoking a function type,
                // so these are positional and must stay in column order.
                append("$mapper(\n")
                columns.forEach { append("$pad${read(it)},\n") }
            }
            append(" ".repeat(indent))
            append(")")
        }
    }

    private fun read(column: Column): String = column.type.read(column.index, column.nullable)

    private fun kdoc(query: ParsedQuery): String = buildString {
        append("/**\n")
        // The query's own prose leads; it was kept out of the statement text.
        query.doc.forEach { line ->
            append(if (line.isBlank()) " *\n" else " * ${escapeComment(line)}\n")
        }
        if (query.doc.isNotEmpty()) append(" *\n")
        append(" * ```sql\n")
        query.sql.split("\n").forEach { append(" * ${escapeComment(it)}\n") }
        append(" * ```\n")
        append(" */\n")
    }

    private fun escapeComment(line: String): String = line.replace("/*", "/ *").replace("*/", "* /")

    private fun sqlConstant(name: String, sql: String): String {
        val lines = sql.split("\n")
        val literals = lines.mapIndexed { index, line ->
            val suffix = if (index < lines.lastIndex) "\\n" else ""
            "\"${escape(line)}$suffix\""
        }
        return "private const val $name: String =\n    " + literals.joinToString(" +\n        ")
    }

    private fun escape(text: String): String = text
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("$", "\\$")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
}
