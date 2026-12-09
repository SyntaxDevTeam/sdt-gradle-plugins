plugins {
    `kotlin-dsl`
    `maven-publish`
}

group = "pl.syntaxdevteam.gradle"
version = "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.yaml:snakeyaml:2.7")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    withSourcesJar()
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        register("permissionCatalog") {
            id = "pl.syntaxdevteam.permission-catalog"
            displayName = "SyntaxDevTeam permission catalog"
            description = "Builds permissions.json for the role generator on SyntaxDevTeam.pl and checks it against plugin.yml and the code."
            implementationClass = "pl.syntaxdevteam.gradle.catalog.PermissionCatalogPlugin"
        }
    }
}

publishing {
    repositories {
        maven {
            name = "Nexus"
            val releases = uri("https://nexus.syntaxdevteam.pl/repository/maven-releases/")
            val snapshots = uri("https://nexus.syntaxdevteam.pl/repository/maven-snapshots/")
            url = if (version.toString().endsWith("SNAPSHOT")) snapshots else releases
            credentials {
                username = System.getenv("NEXUS_USER")
                password = System.getenv("NEXUS_PASSWORD")
            }
        }
    }
}
