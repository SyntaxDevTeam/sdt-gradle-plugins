package pl.syntaxdevteam.gradle.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CatalogBuilderTest {
    private val paper = """
        permissions:
          demo.cmd.ban: { default: op, description: Ban players }
          demo.cmd.check: { default: true, description: Check players }
          demo.max.ban.1h: { default: op, description: Longest ban is 1h }
          demo.max.ban.7d: { default: op, description: Longest ban is 7d }
          demo.max.mute.1h: { default: op, description: Longest mute is 1h }
          demo.max.mute.7d: { default: op, description: Longest mute is 7d }
          demo.*: { children: { demo.cmd.ban: true } }
    """.trimIndent()
    private val metadata = """
        categories:
          - { id: punish, name: { pl: Kary, en: Punishments } }
        permissions:
          demo.cmd.ban: { category: punish, pl: Banowanie, replaces: [demo.ban] }
          demo.cmd.check: { category: punish, pl: Sprawdzanie }
        patterns:
          demo.max.<type>.<time>:
            category: punish
            pl: Maks. <type> na <time>
            values: { type: [ban, mute], time: [1h, 7d] }
          demo.size.<n>: { category: punish, pl: Rozmiar }
        templates:
          - { name: helper, permissions: [demo.cmd.check] }
          - { name: moderator, include: [helper], permissions: [demo.cmd.ban, demo.max.ban.7d] }
    """.trimIndent()
    private val builder = CatalogBuilder("Demo", "demo", "1.0.0")

    @Suppress("UNCHECKED_CAST")
    private fun nodes(result: CatalogBuilder.Result) = (result.catalog["permissions"] as List<Map<String, Any>>).map { it["node"] }

    @Test
    fun `declared permissions and pattern nodes from the descriptor`() {
        val result = builder.build(listOf("paper-plugin.yml" to paper), metadata, emptyMap())
        assertEquals(emptyList(), result.errors)
        assertEquals(listOf("demo.cmd.ban", "demo.cmd.check", "demo.max.ban.1h", "demo.max.ban.7d", "demo.max.mute.1h", "demo.max.mute.7d"), nodes(result))
        @Suppress("UNCHECKED_CAST")
        val max = (result.catalog["permissions"] as List<Map<String, Any>>).first { it["node"] == "demo.max.mute.7d" }
        assertEquals(mapOf("pl" to "Maks. mute na 7d", "en" to "Longest mute is 7d"), max["description"])
        assertEquals("op", max["default"])
        assertEquals("demo.max.<type>.<time>", max["pattern"])
    }

    @Test
    fun `spigot and paper descriptors must agree`() {
        val spigot = """
            permissions:
              demo.cmd.ban: { default: true }
              demo.cmd.other: {}
        """.trimIndent()
        val errors = builder.build(listOf("paper-plugin.yml" to paper, "plugin.yml" to spigot), metadata, emptyMap()).errors
        assertTrue(errors.any { "'demo.cmd.check' is declared in paper-plugin.yml but not in plugin.yml" in it }, errors.toString())
        assertTrue(errors.any { "'demo.cmd.other' is declared in plugin.yml but not in paper-plugin.yml" in it }, errors.toString())
        assertTrue(errors.any { "'demo.cmd.ban' has default 'op' in paper-plugin.yml but 'all' in plugin.yml" in it }, errors.toString())
    }

    @Test
    fun `code must only use declared nodes and covered prefixes`() {
        val code = mapOf(
            "A.kt" to """
                enum class Key(val node: String) { BAN("demo.cmd.ban"), OLD("demo.ban"), GHOST("demo.cmd.ghost") }
                fun max(type: String) = "demo.max.${'$'}type."
                fun size(n: Int) = "demo.size." + n
                fun area() = startsWith("demo.area.")
                fun flag(f: String) = "demo.flag.${'$'}f"
            """.trimIndent(),
        )
        val errors = builder.build(listOf("paper-plugin.yml" to paper), metadata, code).errors
        assertTrue(errors.any { "'demo.cmd.ghost'" in it }, errors.toString())
        assertTrue(errors.none { "'demo.ban'" in it }, "a replaced node is fine: $errors")
        assertTrue(errors.none { "'demo.max." in it || "'demo.size." in it }, "covered by patterns: $errors")
        assertTrue(errors.any { "starting with 'demo.area.'" in it }, errors.toString())
        assertTrue(errors.any { "starting with 'demo.flag.'" in it }, errors.toString())
        assertEquals(3, errors.size, errors.toString())
    }

    @Test
    fun `pattern and template problems`() {
        val bad = metadata.replace("values: { type: [ban, mute], time: [1h, 7d] }", "values: { type: [ban], when: [x] }")
            .replace("demo.max.ban.7d", "demo.max.kick.1h").replace("[ban, mute]", "[ban, kick]")
        val errors = builder.build(listOf("paper-plugin.yml" to paper), bad, emptyMap()).errors
        assertTrue(errors.any { "no values for <time>" in it }, errors.toString())
        assertTrue(errors.any { "unknown <when>" in it }, errors.toString())
        assertTrue(errors.any { "Template 'moderator' names 'demo.max.kick.1h'" in it }, errors.toString())
    }

    @Test
    fun `every permission is described in every descriptor`() {
        val spigot = paper.replace("demo.cmd.check: { default: true, description: Check players }", "demo.cmd.check: { default: true }")
        val errors = builder.build(listOf("paper-plugin.yml" to paper, "plugin.yml" to spigot), metadata, emptyMap()).errors
        assertEquals(listOf("'demo.cmd.check' has no description in plugin.yml (every permission is described in the descriptor)."), errors)
    }

    @Test
    fun `pattern values must be declared`() {
        val bad = metadata.replace("time: [1h, 7d]", "time: [1h, 7d, 30d]")
        val errors = builder.build(listOf("paper-plugin.yml" to paper), bad, emptyMap()).errors
        assertEquals(
            listOf(
                "Pattern 'demo.max.<type>.<time>' lists 'demo.max.ban.30d', which the plugin descriptor does not declare.",
                "Pattern 'demo.max.<type>.<time>' lists 'demo.max.mute.30d', which the plugin descriptor does not declare.",
            ),
            errors,
        )
        val withoutValues = metadata.replace("            values: { type: [ban, mute], time: [1h, 7d] }\n", "")
        assertEquals(emptyList(), builder.build(listOf("p" to paper), withoutValues, emptyMap()).errors)
        val stray = paper.replace("demo.*:", "demo.other.x: { default: op, description: X }\n  demo.*:")
        assertTrue(builder.build(listOf("p" to stray), metadata, emptyMap()).errors.single().contains("'demo.other.x' has no entry"))
    }

    @Test
    fun `role bundles add the prefix and render roles yml`() {
        val roles = CatalogBuilder("Demo", "demo", "1.0.0", "demo.role.")
        val result = roles.build(listOf("p" to paper), metadata, emptyMap())
        assertEquals(emptyList(), result.errors)
        assertEquals("demo.role.", result.catalog["roleNodePrefix"])
        assertEquals(listOf("schema", "plugin", "version", "namespace", "roleNodePrefix", "defaultsToken"), result.catalog.keys.take(6))
        val yaml = roles.defaultRoles(result.templates)
        assertTrue("# Each role becomes the permission demo.role.<name>" in yaml, yaml)
        assertTrue(yaml.endsWith("roles:\n  helper:\n    permissions:\n      - \"demo.cmd.check\"\n  moderator:\n    include: [\"helper\"]\n    permissions:\n      - \"demo.cmd.ban\"\n      - \"demo.max.ban.7d\"\n"), yaml)
        assertTrue("roleNodePrefix" !in builder.build(listOf("p" to paper), metadata, emptyMap()).catalog)
        assertTrue(CatalogBuilder("Demo", "demo", "1", "other.role.").build(listOf("p" to paper), metadata, emptyMap()).errors.single().startsWith("roleNodePrefix"))
    }

    @Test
    fun `legacy aliases stay out of the catalog`() {
        val withAlias = paper + "\n  old.owner: { description: Old, children: { demo.cmd.ban: true } }\n  old.*: { children: { demo.*: true } }"
        assertTrue(builder.build(listOf("p" to withAlias), metadata, emptyMap()).errors.any { "'old.owner' is outside the namespace" in it })
        val result = builder.build(listOf("p" to withAlias), metadata + "\naliases: [old.owner, old.*, gone.node]", emptyMap())
        assertEquals(listOf("Alias 'gone.node' is not declared in any plugin descriptor."), result.errors)
        assertTrue("old.owner" !in nodes(result))
    }

    @Test
    fun `single descriptor entry point still works`() {
        assertEquals(emptyList(), builder.build(paper, metadata, emptyMap()).errors)
    }
}
