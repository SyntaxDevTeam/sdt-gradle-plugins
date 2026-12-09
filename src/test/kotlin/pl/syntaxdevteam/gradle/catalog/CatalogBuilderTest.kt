package pl.syntaxdevteam.gradle.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CatalogBuilderTest {
    private val paper = """
        permissions:
          demo.cmd.ban: { default: op, description: Ban players }
          demo.cmd.check: { default: true, description: Check players }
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
            en: Longest <type> is <time>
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
    fun `declared permissions and expanded patterns`() {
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
            .replace("demo.max.ban.7d", "demo.max.kick.1h")
        val errors = builder.build(listOf("paper-plugin.yml" to paper), bad, emptyMap()).errors
        assertTrue(errors.any { "no values for <time>" in it }, errors.toString())
        assertTrue(errors.any { "unknown <when>" in it }, errors.toString())
        assertTrue(errors.any { "Template 'moderator' names 'demo.max.kick.1h'" in it }, errors.toString())
    }

    @Test
    fun `legacy aliases stay out of the catalog`() {
        val withAlias = paper + "\n  old.owner: { children: { demo.cmd.ban: true } }\n  old.*: { children: { demo.*: true } }"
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
