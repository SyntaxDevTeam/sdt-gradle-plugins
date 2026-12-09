package pl.syntaxdevteam.gradle.catalog

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionCatalogPluginTest {
    private fun project(): File = Files.createTempDirectory("catalog").toFile().apply {
        resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        resolve("build.gradle.kts").writeText(
            """
            plugins {
                base
                id("pl.syntaxdevteam.permission-catalog")
            }
            version = "2.0.0"
            permissionCatalog {
                pluginName.set("Demo")
                namespace.set("demo")
            }
            """.trimIndent(),
        )
        resolve("src/main/resources").mkdirs()
        resolve("src/main/resources/paper-plugin.yml").writeText("permissions:\n  demo.use: { default: true, description: Use the demo }\n")
        resolve("src/main/resources/plugin.yml").writeText("permissions:\n  demo.use: { default: true, description: Use the demo }\n")
        resolve("src/main/catalog").mkdirs()
        resolve("src/main/catalog/permission-catalog.yml").writeText(
            "categories:\n  - { id: main, name: { pl: Główne, en: Main } }\npermissions:\n  demo.use: { category: main, pl: Użycie }\n",
        )
        resolve("src/main/kotlin").mkdirs()
        resolve("src/main/kotlin/A.kt").writeText("val a = \"demo.use\"\n")
    }

    private fun run(dir: File, vararg args: String) = GradleRunner.create().withProjectDir(dir).withPluginClasspath().withArguments(*args)

    @Test
    fun `check writes the catalog with the default paths`() {
        val dir = project()
        val result = run(dir, "check").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":generatePermissionCatalog")?.outcome)
        val json = dir.resolve("build/catalog/permissions.json").readText()
        assertTrue("\"node\": \"demo.use\"" in json && "\"version\": \"2.0.0\"" in json && "\"default\": \"all\"" in json, json)
    }

    @Test
    fun `an undeclared node fails the build`() {
        val dir = project()
        dir.resolve("src/main/kotlin/B.kt").writeText("val b = \"demo.ghost\"\n")
        val result = run(dir, "check").buildAndFail()
        assertTrue("The code uses 'demo.ghost'" in result.output, result.output)
    }

    @Test
    fun `role bundles put roles yml into the jar resources`() {
        val dir = project()
        dir.resolve("build.gradle.kts").writeText(
            dir.resolve("build.gradle.kts").readText().replace("    base\n", "    java\n").replace("namespace.set(\"demo\")", "namespace.set(\"demo\")\n    roleBundles.set(true)"),
        )
        dir.resolve("src/main/catalog/permission-catalog.yml").appendText("templates:\n  - { name: player, permissions: [\"@defaults\"] }\n")
        run(dir, "processResources").build()
        val roles = dir.resolve("build/resources/main/roles.yml").readText()
        assertTrue(roles.endsWith("roles:\n  player:\n    permissions:\n      - \"@defaults\"\n"), roles)
        assertTrue("\"roleNodePrefix\": \"demo.role.\"" in dir.resolve("build/catalog/permissions.json").readText())
    }
}
