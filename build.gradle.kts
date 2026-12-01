import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    java
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.optona.multiserver"
version = providers.gradleProperty("pluginVersion").get()

java {
    // The IntelliJ 2026.2 platform is compiled to Java 25 bytecode.
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (!localPath.isNullOrBlank() && file(localPath).exists()) {
            local(localPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }
        bundledPlugin("com.intellij.java")
        pluginVerifier()
    }
    // The server (daemon, MCP bridge, CLI) travels in the plugin's lib folder as multiserver-server.jar.
    implementation(project(":core"))
}

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("sinceBuild")
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, providers.gradleProperty("verifyOldestVersion"))
            providers.gradleProperty("platformLocalPath").orNull
                ?.takeIf { file(it).exists() }
                ?.let { local(file(it)) }
        }
    }
    publishing {
        token = providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // 2025.1+ IDEs run on Java 21.
    options.release = 21
}

// runIde can open a project on start: .\gradlew.bat runIde -PrunIdeProject=<folder>
tasks.named<JavaExec>("runIde") {
    providers.gradleProperty("runIdeProject").orNull?.let { args(file(it).absolutePath) }
}
