package pl.syntaxdevteam.gradle.catalog

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * `pl.syntaxdevteam.permission-catalog`: writes build/catalog/permissions.json for the role
 * generator on SyntaxDevTeam.pl and fails `check` when the catalog and the plugin disagree.
 *
 * ```
 * permissionCatalog {
 *     pluginName.set("PunisherX")
 *     namespace.set("punisherx")
 *     // the one source of permissions; a Spigot descriptor must declare the same ones
 *     descriptors.from("src/main/resources/paper-plugin.yml", "../punisherx-spigot/src/main/resources/plugin.yml")
 *     metadata.set(file("src/main/catalog/permission-catalog.yml"))
 *     sources.from("src/main/kotlin", "../punisherx-spigot/src/main/kotlin")
 *     roleBundles.set(true) // SyntaxCore role bundles: punisherx.role.<role> from roles.yml
 * }
 * ```
 * Defaults: descriptors = src/main/resources/paper-plugin.yml or plugin.yml, metadata =
 * src/main/catalog/permission-catalog.yml, sources = src/main/kotlin and src/main/java.
 * With `roleBundles`, the catalog carries `roleNodePrefix` (`<namespace>.role.`) and the templates
 * become the default `roles.yml`, added to the JAR by processResources (other modules can add
 * [GeneratePermissionCatalog.resources] too).
 * CI publishes the file: `POST /api/v2/builds/ci/<project>/permissions` (same token as the JAR).
 */
class PermissionCatalogPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create("permissionCatalog", PermissionCatalogExtension::class.java)
        extension.pluginName.convention(project.name)
        extension.version.convention(project.provider { project.version.toString() })
        extension.output.convention(project.layout.buildDirectory.file("catalog/permissions.json"))
        extension.roleBundles.convention(false)
        extension.metadata.convention(project.layout.projectDirectory.file("src/main/catalog/permission-catalog.yml"))
        val defaultDescriptors = project.provider {
            listOf("src/main/resources/paper-plugin.yml", "src/main/resources/plugin.yml").map { project.file(it) }.filter { it.isFile }
        }
        val defaultSources = project.provider {
            listOf("src/main/kotlin", "src/main/java").map { project.file(it) }.filter { it.isDirectory }
        }

        val generate = project.tasks.register("generatePermissionCatalog", GeneratePermissionCatalog::class.java) {
            group = "build"
            description = "Writes the permission catalog (build/catalog/permissions.json) and checks it against the plugin."
            pluginName.set(extension.pluginName)
            namespace.set(extension.namespace)
            pluginVersion.set(extension.version)
            descriptors.from(project.provider { if (extension.descriptors.isEmpty) defaultDescriptors.get() else extension.descriptors.files.toList() })
            metadata.set(extension.metadata)
            sources.from(project.provider { if (extension.sources.isEmpty) defaultSources.get() else extension.sources.files.toList() })
            output.set(extension.output)
            roleNodePrefix.set(extension.roleBundles.zip(extension.namespace) { on, ns -> if (on) "$ns.role." else "" })
            resources.set(project.layout.buildDirectory.dir("catalog/resources"))
            baseDirectory.set(project.rootProject.layout.projectDirectory)
        }
        project.plugins.withId("base") { project.tasks.named("check") { dependsOn(generate) } }
        // roles.yml in the JAR, only for plugins with role bundles (the file is the default of the plugin folder).
        project.plugins.withId("java") {
            project.afterEvaluate {
                if (extension.roleBundles.get()) {
                    project.tasks.named("processResources", org.gradle.api.tasks.Copy::class.java) { from(generate.flatMap { it.resources }) }
                }
            }
        }
    }
}

abstract class PermissionCatalogExtension {
    abstract val pluginName: Property<String>
    abstract val namespace: Property<String>
    abstract val version: Property<String>
    /** plugin.yml / paper-plugin.yml; the first gives the order and the English descriptions. */
    abstract val descriptors: ConfigurableFileCollection
    abstract val metadata: RegularFileProperty
    abstract val sources: ConfigurableFileCollection
    abstract val output: RegularFileProperty
    /** The plugin registers `<namespace>.role.<role>` from roles.yml (SyntaxCore role bundles). */
    abstract val roleBundles: Property<Boolean>
}

@CacheableTask
abstract class GeneratePermissionCatalog : DefaultTask() {
    @get:Input abstract val pluginName: Property<String>
    @get:Input abstract val namespace: Property<String>
    @get:Input abstract val pluginVersion: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val descriptors: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val metadata: RegularFileProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:OutputFile abstract val output: RegularFileProperty
    /** `<namespace>.role.` with role bundles, empty without. */
    @get:Input abstract val roleNodePrefix: Property<String>
    /** Resources for the JAR: roles.yml with role bundles (the templates), empty without. */
    @get:org.gradle.api.tasks.OutputDirectory abstract val resources: DirectoryProperty
    /** Only for readable paths in messages. */
    @get:Internal abstract val baseDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val root = baseDirectory.get().asFile.toPath()
        val texts = sources.asFileTree.matching { include("**/*.kt", "**/*.java") }.files.sorted()
            .associate { root.relativize(it.toPath()).toString() to it.readText() }
        val prefix = roleNodePrefix.get().ifEmpty { null }
        val builder = CatalogBuilder(pluginName.get(), namespace.get(), pluginVersion.get(), prefix)
        val result = builder
            .build(descriptors.files.map { root.relativize(it.toPath()).toString() to it.readText() }, metadata.get().asFile.readText(), texts)
        if (result.errors.isNotEmpty()) {
            throw GradleException(
                "The permission catalog does not match the plugin (${result.errors.size}):\n" +
                    result.errors.joinToString("\n") { "  - $it" } +
                    "\nFix ${root.relativize(metadata.get().asFile.toPath())} or the plugin descriptors.",
            )
        }
        val file = output.get().asFile
        file.parentFile.mkdirs()
        file.writeText(Json.write(result.catalog) + "\n")
        val resourceDir = resources.get().asFile
        resourceDir.deleteRecursively()
        resourceDir.mkdirs()
        if (prefix != null) resourceDir.resolve("roles.yml").writeText(builder.defaultRoles(result.templates))
        logger.lifecycle("Permission catalog: ${result.permissions} permissions -> ${root.relativize(file.toPath())}")
    }
}
