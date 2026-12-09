# SyntaxDevTeam Gradle plugins

Gradle plugins shared by the SyntaxDevTeam Minecraft plugins. Published to the SyntaxDevTeam Nexus
(`https://nexus.syntaxdevteam.pl/repository/maven-releases/`) when a `v*` tag is pushed.

## `pl.syntaxdevteam.permission-catalog`

Builds `build/catalog/permissions.json` for the role generator on
[SyntaxDevTeam.pl](https://syntaxdevteam.pl/role-generator) and fails `check` when the
permissions of the plugin, its descriptors and its code disagree.

**One source of permissions: the plugin descriptors.** `paper-plugin.yml` (and `plugin.yml`, when
the plugin also ships for Spigot) declare every permission with its `default` and English
description; both descriptors must declare the same permissions with the same defaults.
`src/main/catalog/permission-catalog.yml` adds only what a descriptor cannot hold: categories,
Polish descriptions, renamed nodes, ready roles and patterns for permissions built at run time.

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://nexus.syntaxdevteam.pl/repository/maven-releases/")
    }
}

// build.gradle.kts of the Paper module
plugins {
    id("pl.syntaxdevteam.permission-catalog") version "1.1.0"
}

permissionCatalog {
    pluginName.set("PunisherX")
    namespace.set("punisherx")
    // defaults: src/main/resources/paper-plugin.yml and/or plugin.yml, src/main/kotlin + src/main/java,
    // src/main/catalog/permission-catalog.yml
    descriptors.from("src/main/resources/paper-plugin.yml", "../punisherx-spigot/src/main/resources/plugin.yml")
    sources.from("src/main/kotlin", "../punisherx-spigot/src/main/kotlin")
}
```

### permission-catalog.yml

```yaml
categories:
  - id: punish
    name: { pl: Nakładanie kar, en: Punishing }

permissions:                     # one entry per permission declared in the descriptors
  punisherx.cmd.ban:
    category: punish
    pl: Banowanie graczy
    en: Ban players              # optional, overrides the descriptor's description
    replaces: [punisherx.ban]    # old names; saved roles are migrated to the new one
    since: 1.9.0                 # optional

patterns:                        # permissions the code builds at run time
  punisherx.max.<type>.<time>:
    category: punish
    pl: Najdłuższa kara <type> to <time>
    default: op                  # optional, op like any unregistered permission
    values:                      # optional: concrete nodes offered in the generator
      type: [ban, mute, jail]
      time: [1h, 1d, 7d, 30d]

templates:                       # ready roles in the generator
  - name: helper
    permissions: [punisherx.cmd.check]
  - name: moderator
    include: [helper]
    permissions: [punisherx.cmd.ban, punisherx.max.ban.7d]

ignoreSourceNodes: []            # literals in the code that are not permissions ("ns.prefix.*" for prefixes)
aliases: [grx.owner, grx.*]      # legacy descriptor nodes that only grant others; not in the catalog
```

What fails the build:

- a permission declared in one descriptor but not the other, or with a different `default`;
- a declared permission without `category` / `pl`, or metadata for an undeclared one;
- a literal `"ns.x.y"` in the code that is neither declared nor an old name (`replaces`);
- a node the code builds (`"ns.max.$type"`, `"ns.size." + n`, `startsWith("ns.flag.")`) that no
  pattern covers;
- templates naming unknown permissions or roles.

CI uploads the file next to the JAR: `POST https://syntaxdevteam.pl/api/v2/builds/ci/<project>/permissions`
with the build token (`X-Build-Token`).
