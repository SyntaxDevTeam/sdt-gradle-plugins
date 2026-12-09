package pl.syntaxdevteam.gradle.catalog

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * Builds the permission catalog (permissions.json, schema 2) read by the role generator on
 * SyntaxDevTeam.pl (miniPORTAL docs/ROLE_GENERATOR.md, section 3.1).
 *
 * One source of permissions: the plugin descriptors (plugin.yml / paper-plugin.yml) declare
 * every permission with its `default` and `description` – also the ones a PermissionChecker
 * describes in code and the concrete nodes of `patterns`. With both a Spigot and a Paper
 * descriptor, both must declare the same permissions with the same defaults. The catalog
 * metadata file only adds what a descriptor cannot hold: category, Polish description, renamed
 * nodes (`replaces`), `since`, the ready roles (templates) and `patterns` – families of nodes the
 * code builds at run time (e.g. `punisherx.max.<type>.<time>`). A pattern covers those names in
 * the code and gives its category and Polish text (with the placeholders filled in) to every
 * declared node it matches, so such nodes need no own metadata entry.
 *
 * With [roleNodePrefix] (plugins using SyntaxCore role bundles) the catalog switches the role
 * generator to roles mode: each role is one permission `<prefix><role>` the plugin registers from
 * its roles.yml; [defaultRoles] renders the templates as that file.
 *
 * Every problem is collected, so one build lists all of them:
 * - descriptors that disagree, or a declared permission without category or Polish description;
 * - metadata for a permission no descriptor declares (stale entry);
 * - a node written in the code that is neither declared nor a known old name, and a node the code
 *   builds at run time (`"ns.max.$type"`, `"ns.size." + n`) that no pattern covers;
 * - templates naming unknown permissions or roles.
 */
class CatalogBuilder(
    private val pluginName: String,
    private val namespace: String,
    private val version: String,
    private val roleNodePrefix: String? = null,
) {
    data class Result(val catalog: Map<String, Any>, val errors: List<String>, val permissions: Int, val templates: List<Map<String, Any>> = emptyList())

    /** Back-compatible entry point for a single descriptor. */
    fun build(descriptorYaml: String, metadataYaml: String, sources: Map<String, String>): Result =
        build(listOf("plugin descriptor" to descriptorYaml), metadataYaml, sources)

    /** [descriptors]: (label, YAML) pairs; the first one gives the order and the English descriptions. */
    fun build(descriptors: List<Pair<String, String>>, metadataYaml: String, sources: Map<String, String>): Result {
        val errors = mutableListOf<String>()
        val metadata = load(metadataYaml, "metadata", errors)
        if (descriptors.isEmpty()) errors += "No plugin descriptor (plugin.yml / paper-plugin.yml) is configured."

        // Legacy aliases (e.g. grx.owner -> gdx.owner): declared only to grant other nodes, not part of the catalog.
        val aliases = (metadata["aliases"] as? List<*>).orEmpty().map { it.toString() }.toSet()
        val parsed = descriptors.map { (label, text) -> label to declaredIn(load(text, label, errors), aliases) }
        val declaredAnywhere = parsed.flatMap { it.second.nodes.keys + it.second.wildcards + it.second.aliases }.toSet()
        aliases.filter { it !in declaredAnywhere }.forEach { errors += "Alias '$it' is not declared in any plugin descriptor." }
        val declared = parsed.firstOrNull()?.second?.nodes ?: linkedMapOf()
        val declaredWildcards = parsed.flatMap { it.second.wildcards }.toSet()
        if (declared.isEmpty()) errors += "The plugin descriptor declares no permissions."
        val (firstLabel, first) = parsed.firstOrNull() ?: ("" to Declared(linkedMapOf(), emptyList(), emptyList()))
        parsed.forEach { (label, it) ->
            it.nodes.filterValues { entry -> entry["description"]?.toString()?.trim().isNullOrEmpty() }.keys
                .forEach { node -> errors += "'$node' has no description in $label (every permission is described in the descriptor)." }
        }
        parsed.drop(1).forEach { (label, other) ->
            (first.nodes.keys - other.nodes.keys).forEach { errors += "'$it' is declared in $firstLabel but not in $label." }
            (other.nodes.keys - first.nodes.keys).forEach { errors += "'$it' is declared in $label but not in $firstLabel." }
            first.nodes.forEach { (node, entry) ->
                val theirs = other.nodes[node] ?: return@forEach
                val mine = bukkitDefault(entry["default"], node, mutableListOf())
                val their = bukkitDefault(theirs["default"], node, mutableListOf())
                if (mine != their) errors += "'$node' has default '$mine' in $firstLabel but '$their' in $label."
            }
        }

        val categories = (metadata["categories"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val categoryIds = categories.mapNotNull { it["id"]?.toString() }.toSet()
        categories.forEach { category ->
            val id = category["id"]?.toString()
            if (id == null || !CATEGORY.matches(id)) errors += "Category id '$id' must match ${CATEGORY.pattern}."
            if (names(category["name"]).isEmpty()) errors += "Category '$id' needs name.pl and name.en."
        }
        val meta = (metadata["permissions"] as? Map<*, *>).orEmpty()
            .entries.associate { (key, value) -> key.toString() to (value as? Map<*, *> ?: emptyMap<Any, Any>()) }

        val patterns = (metadata["patterns"] as? Map<*, *>).orEmpty().map { (key, value) ->
            val pattern = key.toString()
            val info = value as? Map<*, *> ?: emptyMap<Any, Any>()
            val placeholders = PLACEHOLDER.findAll(pattern).map { it.groupValues[1] }.toList()
            val prefix = pattern.substringBefore('<')
            if (placeholders.isEmpty()) errors += "Pattern '$pattern' has no <placeholder>."
            if (!prefix.startsWith("$namespace.")) errors += "Pattern '$pattern' is outside the namespace '$namespace'."
            val category = info["category"]?.toString()
            if (category == null || category !in categoryIds) errors += "Pattern '$pattern' has unknown category '$category'."
            val pl = info["pl"]?.toString()?.trim().orEmpty()
            if (pl.isEmpty()) errors += "Pattern '$pattern' has no Polish description (pl)."
            var values = (info["values"] as? Map<*, *>)?.entries?.associate { (name, list) ->
                name.toString() to (list as? List<*>).orEmpty().map { it.toString() }
            }
            if (values != null) {
                placeholders.filter { values!![it].isNullOrEmpty() }.forEach { errors += "Pattern '$pattern' has no values for <$it>." }
                values.keys.filter { it !in placeholders }.forEach { errors += "Pattern '$pattern' lists values for unknown <$it>." }
                if (placeholders.any { values!![it].isNullOrEmpty() }) values = null
            }
            val regex = Regex(PLACEHOLDER.split(pattern).joinToString("([a-z0-9_-]+)") { Regex.escape(it) })
            Pattern(pattern, prefix, placeholders, category ?: "", pl, values, regex)
        }

        val permissions = mutableListOf<Map<String, Any>>()
        val replacedBy = linkedMapOf<String, String>()
        declared.forEach { (node, entry) ->
            if (!NODE.matches(node)) {
                errors += "Permission '$node' is not a valid node (${NODE.pattern})."
                return@forEach
            }
            if (!node.startsWith("$namespace.")) errors += "Permission '$node' is outside the namespace '$namespace'."
            val matched = patterns.firstNotNullOfOrNull { pattern -> pattern.regex.matchEntire(node)?.let { pattern to it } }
            val info = meta[node] ?: matched?.let { (pattern, match) ->
                val fill = pattern.placeholders.withIndex().associate { (i, name) -> name to match.groupValues[i + 1] }
                mapOf("category" to pattern.category, "pl" to PLACEHOLDER.replace(pattern.pl) { fill[it.groupValues[1]] ?: it.value })
            }
            if (info == null) {
                errors += "Permission '$node' has no entry in the catalog metadata (category and pl description) and matches no pattern."
                return@forEach
            }
            val category = info["category"]?.toString()
            if (category == null || category !in categoryIds) errors += "Permission '$node' has unknown category '$category'."
            val pl = info["pl"]?.toString()?.trim().orEmpty()
            if (pl.isEmpty()) errors += "Permission '$node' has no Polish description (pl)."
            val en = (info["en"] ?: entry["description"])?.toString()?.trim().orEmpty()
            val default = bukkitDefault(entry["default"], node, errors)
            val replaces = (info["replaces"] as? List<*>).orEmpty().map { it.toString() }
            replaces.forEach { old ->
                when {
                    old in declared -> errors += "Permission '$node' replaces '$old', which is still declared."
                    replacedBy.containsKey(old) -> errors += "Node '$old' is replaced by both '${replacedBy[old]}' and '$node'."
                    !NODE.matches(old) -> errors += "Permission '$node' replaces the invalid node '$old'."
                    else -> replacedBy[old] = node
                }
            }
            val since = info["since"]?.toString()
            permissions += linkedMapOf<String, Any>(
                "node" to node,
                "category" to (category ?: ""),
                "default" to default,
                "description" to linkedMapOf("pl" to pl, "en" to en).filterValues { it.isNotEmpty() },
            ).apply {
                if (matched != null) put("pattern", matched.first.pattern)
                if (since != null) put("since", since)
                if (replaces.isNotEmpty()) put("replaces", replaces)
            }
        }
        meta.keys.filter { it !in declared }.forEach { errors += "Catalog metadata names '$it', which the plugin descriptor does not declare." }

        // Patterns: families of declared nodes the code builds at run time. `values`, when given,
        // must name nodes the descriptor declares.
        for (pattern in patterns) {
            val values = pattern.values ?: continue
            var combinations = listOf(emptyMap<String, String>())
            pattern.placeholders.forEach { name -> combinations = combinations.flatMap { done -> values.getValue(name).map { done + (name to it) } } }
            if (combinations.size > MAX_PATTERN_NODES) {
                errors += "Pattern '${pattern.pattern}' expands to ${combinations.size} permissions (at most $MAX_PATTERN_NODES)."
                continue
            }
            combinations.map { combination -> PLACEHOLDER.replace(pattern.pattern) { combination[it.groupValues[1]] ?: it.value } }
                .filter { it !in declared }
                .forEach { errors += "Pattern '${pattern.pattern}' lists '$it', which the plugin descriptor does not declare." }
        }
        val patternPrefixes = patterns.map { it.prefix }

        // Nodes the code checks must exist on the server (declared) or be a known old name;
        // nodes the code builds at run time must be covered by a pattern.
        val ignored = (metadata["ignoreSourceNodes"] as? List<*>).orEmpty().map { it.toString() }.toSet()
        val wildcardRoots = declaredWildcards.map { it.removeSuffix(".*") }.toSet()
        val ns = Regex.escape(namespace)
        val literal = Regex("\"($ns\\.[a-z0-9_.-]*[a-z0-9_-])\"")
        val dynamic = Regex("\"($ns\\.[a-z0-9_.-]*)(?:\\$|\"\\s*\\+)")
        // "ns.size." – a prefix the code completes or compares with startsWith
        val prefixLiteral = Regex("\"($ns\\.[a-z0-9_.-]*\\.)\"")
        val undeclared = sortedMapOf<String, String>()
        val uncovered = sortedMapOf<String, String>()
        sources.forEach { (file, text) ->
            literal.findAll(text).map { it.groupValues[1] }.forEach { node ->
                if (node !in declared && node !in replacedBy && node !in ignored && node !in wildcardRoots) undeclared.putIfAbsent(node, file)
            }
            (dynamic.findAll(text) + prefixLiteral.findAll(text)).map { it.groupValues[1] }.forEach { prefix ->
                val covered = patternPrefixes.any { it.startsWith(prefix) || prefix.startsWith(it) } ||
                    ignored.any { it.endsWith("*") && prefix.startsWith(it.removeSuffix("*")) }
                if (!covered) uncovered.putIfAbsent(prefix, file)
            }
        }
        undeclared.forEach { (node, file) ->
            errors += "The code uses '$node' ($file), but the plugin descriptor does not declare it and no permission replaces it."
        }
        uncovered.forEach { (prefix, file) ->
            errors += "The code builds permissions starting with '$prefix' ($file); describe them under `patterns` (e.g. '$prefix<name>')."
        }

        val nodes = permissions.map { it["node"] as String }
        val templates = (metadata["templates"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val templateNames = templates.mapNotNull { it["name"]?.toString() }.toSet()
        val catalogTemplates = templates.map { template ->
            val name = template["name"]?.toString().orEmpty()
            if (!ROLE.matches(name)) errors += "Template name '$name' must match ${ROLE.pattern}."
            val include = (template["include"] as? List<*>).orEmpty().map { it.toString() }
            include.filter { it !in templateNames || it == name }.forEach { errors += "Template '$name' includes unknown template '$it'." }
            val entries = (template["permissions"] as? List<*>).orEmpty().map { it.toString().trim() }
            entries.forEach { entry ->
                val token = entry.removePrefix("-").trim()
                val known = when {
                    token == DEFAULTS -> true
                    !token.startsWith("$namespace.") -> true // other plugins pass through
                    token.endsWith(".*") -> nodes.any { it.startsWith(token.removeSuffix("*")) }
                    else -> token in nodes
                }
                if (!known) errors += "Template '$name' names '$entry', which is not a permission of this catalog."
            }
            linkedMapOf("name" to name, "include" to include, "permissions" to entries)
        }

        val catalog = linkedMapOf<String, Any>(
            "schema" to 2,
            "plugin" to pluginName,
            "version" to version,
            "namespace" to namespace,
        ).apply {
            if (roleNodePrefix != null) put("roleNodePrefix", roleNodePrefix)
        } + linkedMapOf<String, Any>(
            "defaultsToken" to DEFAULTS,
            "categories" to categories.map { linkedMapOf("id" to it["id"].toString(), "name" to names(it["name"])) },
            "permissions" to permissions,
            "templates" to catalogTemplates,
        )
        if (roleNodePrefix != null && !Regex("${Regex.escape(namespace)}\\.([a-z0-9_-]+\\.)+").matches(roleNodePrefix)) {
            errors += "roleNodePrefix '$roleNodePrefix' must start with '$namespace.' and end with a dot."
        }
        return Result(catalog, errors, permissions.size, catalogTemplates)
    }

    /**
     * The templates as roles.yml, the file SyntaxCore role bundles read (the same format as
     * FoundationX roles.yml and the role generator's download): copied to the plugin folder on
     * the first start, then owned by the administrator.
     */
    fun defaultRoles(templates: List<Map<String, Any>>): String = buildString {
        val prefix = roleNodePrefix ?: "$namespace.role."
        listOf(
            "$pluginName roles: bundles of permissions for the ranks of your server.",
            "Each role becomes the permission $prefix<name>; give it to a group once, e.g.",
            "  lp group moderator permission set ${prefix}moderator true",
            "and the group gets everything the role lists. Edit this file (or build it with the role",
            "generator on https://syntaxdevteam.pl), then reload the plugin.",
            "",
            "  include:      roles whose permissions this role gets as well",
            "  permissions:  applied in order after the includes:",
            "    \"$namespace.some.permission\"   grants a permission (permissions of other plugins work too)",
            "    \"-$namespace.some.permission\"  takes it away (the role sets it to false)",
            "    \"$namespace.admin.*\"           every $pluginName permission below that prefix",
            "    \"$DEFAULTS\"                    every permission players have by default (kept up to date)",
            "",
            "Role names: a-z, 0-9, _ and -.",
        ).forEach { append(if (it.isEmpty()) "#" else "# $it").append('\n') }
        append("roles:\n")
        for (template in templates) {
            append("  ").append(template["name"]).append(":\n")
            val include = (template["include"] as? List<*>).orEmpty()
            if (include.isNotEmpty()) append("    include: ").append(include.joinToString(", ", "[", "]") { quote(it.toString()) }).append('\n')
            val entries = (template["permissions"] as? List<*>).orEmpty()
            if (entries.isEmpty()) append("    permissions: []\n") else {
                append("    permissions:\n")
                entries.forEach { append("      - ").append(quote(it.toString())).append('\n') }
            }
        }
    }

    private fun quote(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private class Pattern(
        val pattern: String,
        val prefix: String,
        val placeholders: List<String>,
        val category: String,
        val pl: String,
        val values: Map<String, List<String>>?,
        val regex: Regex,
    )

    private class Declared(val nodes: LinkedHashMap<String, Map<*, *>>, val wildcards: List<String>, val aliases: List<String>)

    /** Permissions of one descriptor; `x.*` entries are wildcards, children of any entry count as declared too. */
    private fun declaredIn(descriptor: Map<*, *>, aliases: Set<String>): Declared {
        val nodes = linkedMapOf<String, Map<*, *>>()
        val wildcards = mutableListOf<String>()
        val found = mutableListOf<String>()
        (descriptor["permissions"] as? Map<*, *>).orEmpty().forEach { (key, value) ->
            val node = key.toString()
            when {
                node in aliases -> found += node
                node.endsWith(".*") -> wildcards += node
                else -> nodes[node] = value as? Map<*, *> ?: emptyMap<Any, Any>()
            }
        }
        return Declared(nodes, wildcards, found)
    }

    private fun load(text: String, label: String, errors: MutableList<String>): Map<*, *> = try {
        Yaml(SafeConstructor(LoaderOptions())).load<Any?>(text) as? Map<*, *> ?: emptyMap<Any, Any>().also { errors += "The $label is not a YAML map." }
    } catch (error: Exception) {
        errors += "The $label is not valid YAML: ${error.message?.lineSequence()?.first()}"
        emptyMap<Any, Any>()
    }

    private fun names(value: Any?): Map<String, String> =
        (value as? Map<*, *>).orEmpty().entries
            .filter { (key, text) -> key.toString().matches(Regex("[a-z]{2}")) && text != null }
            .associate { (key, text) -> key.toString() to text.toString() }

    /** Bukkit's PermissionDefault names (true, false, op, not op and their aliases); missing = op. */
    private fun bukkitDefault(value: Any?, node: String, errors: MutableList<String>): String {
        if (value == null) return "op"
        return when (value.toString().trim().lowercase().replace("_", " ")) {
            "true" -> "all"
            "false" -> "none"
            "op", "isop", "operator", "isoperator", "admin", "isadmin" -> "op"
            "not op", "!op", "notop", "!operator", "notoperator", "not operator", "!admin", "notadmin", "not admin" -> "not_op"
            else -> "op".also { errors += "Permission '$node' has an unknown default '$value'." }
        }
    }

    companion object {
        const val DEFAULTS = "@defaults"
        const val MAX_PATTERN_NODES = 200
        val NODE = Regex("[a-z0-9][a-z0-9._-]{0,199}")
        val CATEGORY = Regex("[a-z0-9_-]{1,64}")
        val ROLE = Regex("[a-z0-9_-]{1,32}")
        val PLACEHOLDER = Regex("<([a-z][a-z0-9_]*)>")
    }
}

/** Minimal JSON writer for maps, lists, strings, numbers and booleans, keeping key order. */
internal object Json {
    fun write(value: Any?, indent: String = ""): String = when (value) {
        null -> "null"
        is String -> quote(value)
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> if (value.isEmpty()) "{}" else value.entries.joinToString(",\n", "{\n", "\n$indent}") { (key, item) ->
            "$indent  ${quote(key.toString())}: ${write(item, "$indent  ")}"
        }
        is List<*> -> when {
            value.isEmpty() -> "[]"
            value.all { it is String || it is Number } -> value.joinToString(", ", "[", "]") { write(it) }
            else -> value.joinToString(",\n", "[\n", "\n$indent]") { "$indent  ${write(it, "$indent  ")}" }
        }
        else -> quote(value.toString())
    }

    private fun quote(text: String): String = buildString {
        append('"')
        text.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}
