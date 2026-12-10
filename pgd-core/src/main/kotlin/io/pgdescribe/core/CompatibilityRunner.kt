package io.pgdescribe.core

import java.nio.file.Path

/** Compare the deployed queries against the migration sets on either side of a rolling deploy. */
public object CompatibilityRunner {
    public fun run(deployed: CheckConfig, candidateMigrations: Path, log: (String) -> Unit = {}): CheckReport {
        val sources = readQuerySources(deployed.queriesDir)
        val diagnostics = sources.diagnostics.map {
            if (it.code == Diagnostic.NO_QUERIES) it.copy(severity = Severity.ERROR) else it
        }.toMutableList()
        if (sources.queries.isEmpty()) {
            if (diagnostics.isEmpty()) {
                diagnostics += Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.NO_QUERIES,
                    file = deployed.queriesDir.toString(),
                    line = 1,
                    message = "No named deployed queries found.",
                )
            }
            return CheckReport(false, 0, 0, diagnostics, deployedMigrationsApplied = 0)
        }

        for (query in sources.queries) {
            val offset = WildcardProjection.firstOffset(query.sql) ?: continue
            val (lineOffset, column) = SqlErrors.offsetToLineColumn(query.sql, offset + 1)
            diagnostics += Diagnostic(
                severity = Severity.WARNING,
                code = Diagnostic.WILDCARD_PROJECTION,
                file = query.file.toString(),
                line = query.sqlStartLine + lineOffset,
                column = column,
                query = query.name,
                message = "Wildcard projection can change when the schema changes.",
                hint = "List the result columns explicitly in the next release.",
            )
        }

        val parsed = sources.copy(diagnostics = emptyList())
        val beforeTypes = mutableMapOf<String, SignatureTypes>()
        val afterTypes = mutableMapOf<String, SignatureTypes>()
        val before = ProjectAnalyzer.analyze(deployed, { log("Deployed: $it") }, parsed, beforeTypes)
        val after = ProjectAnalyzer.analyze(
            deployed.copy(migrationsDir = candidateMigrations), { log("Candidate: $it") }, parsed, afterTypes,
        )
        diagnostics += before.diagnostics.map { it.against("deployed") }
        diagnostics += after.diagnostics.map { it.against("candidate") }

        val deployedQueries = before.analyzed.associateBy { it.query.name }
        for (candidate in after.analyzed) {
            val name = candidate.query.name
            val original = deployedQueries[name] ?: continue
            val oldTypes = beforeTypes[name] ?: continue
            val newTypes = afterTypes[name] ?: continue
            diagnostics += compare(original, candidate, oldTypes, newTypes)
        }

        return CheckReport(
            ok = diagnostics.none { it.severity == Severity.ERROR },
            migrationsApplied = after.migrationsApplied,
            queriesChecked = maxOf(before.queriesParsed, after.queriesParsed),
            diagnostics = diagnostics.sortedWith(compareBy({ it.file }, { it.line }, { it.code })),
            nullability = before.nullability ?: after.nullability,
            deployedMigrationsApplied = before.migrationsApplied,
        )
    }

    private fun Diagnostic.against(stage: String): Diagnostic = copy(
        detail = listOfNotNull("Evaluated against $stage migrations.", detail).joinToString(" "),
    )

    private fun compare(
        before: AnalyzedQuery,
        after: AnalyzedQuery,
        beforeTypes: SignatureTypes,
        afterTypes: SignatureTypes,
    ): List<Diagnostic> = buildList {
        val query = before.query
        fun change(
            code: String, message: String, old: String, new: String, position: Int? = null, line: Int = query.headerLine,
        ) {
            add(Diagnostic(
                severity = Severity.ERROR,
                code = code,
                file = query.file.toString(),
                line = line,
                query = query.name,
                message = message,
                change = SignatureChange(old, new, position),
            ))
        }

        for ((index, old) in beforeTypes.params.toSortedMap()) {
            val new = afterTypes.params.getValue(index)
            if (old != new) {
                change(Diagnostic.COMPAT_PARAMETER_TYPE, "Parameter \$$index changed type.",
                    old.joinToString(" / "), new.joinToString(" / "), index)
            }
        }
        for (predicate in query.predicates) {
            val oldParams = beforeTypes.predicateParams[predicate.name] ?: continue
            val newParams = afterTypes.predicateParams[predicate.name] ?: continue
            for ((index, old) in oldParams.toSortedMap()) {
                val new = newParams.getValue(index)
                if (old != new) {
                    change(
                        Diagnostic.COMPAT_PARAMETER_TYPE, "Predicate '${predicate.name}' parameter \$$index changed type.",
                        old.joinToString(" / "), new.joinToString(" / "), index, predicate.line,
                    )
                }
            }
        }

        val copy = query.cardinality.isCopy
        val kind = if (copy) "COPY" else "Result"
        if (before.columns.size != after.columns.size) {
            change(Diagnostic.COMPAT_RESULT_COUNT, "$kind column count changed.",
                before.columns.size.toString(), after.columns.size.toString())
        }
        for ((old, new) in before.columns.zip(after.columns)) {
            val index = old.index
            if (old.label != new.label) {
                change(Diagnostic.COMPAT_RESULT_LABEL, "$kind column $index changed label.", old.label, new.label, index)
            }
            val oldType = beforeTypes.columns[index - 1]
            val newType = afterTypes.columns[index - 1]
            if (oldType != newType) {
                change(Diagnostic.COMPAT_RESULT_TYPE, "$kind column $index changed type.", oldType, newType, index)
            }
            if (!copy && !old.nullable && new.nullable) {
                change(Diagnostic.COMPAT_NULLABILITY, "Result column $index became nullable.", "non-null", "nullable", index)
            }
            if (copy && old.nullable && !new.nullable) {
                change(Diagnostic.COMPAT_NULLABILITY, "COPY column $index became non-null.", "nullable", "non-null", index)
            }
        }
    }
}
