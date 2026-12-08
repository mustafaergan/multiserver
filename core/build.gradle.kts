plugins {
    java
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

repositories {
    mavenCentral()
}

// The Tomcat distribution the end-to-end test starts; nothing of it is shipped.
val tomcatDist: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val tomcatVersion = providers.gradleProperty("tomcatTestVersion").get()

dependencies {
    tomcatDist("org.apache.tomcat:tomcat:$tomcatVersion@zip")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // The daemon runs on whatever Java starts it (the IDE's runtime or the one on PATH); 17 is the floor.
    options.release = 17
}

tasks.jar {
    archiveFileName = "multiserver-server.jar"
    manifest {
        attributes(
            "Main-Class" to "com.optona.multiserver.core.Main",
            "Implementation-Version" to rootProject.version.toString(),
        )
    }
}

// The only test source is the end-to-end program (run with :core:e2e); "build" must not fail for lack of unit tests.
tasks.test {
    failOnNoDiscoveredTests = false
}

val unpackTomcat = tasks.register<Sync>("unpackTomcat") {
    from({ tomcatDist.map { zipTree(it) } })
    into(layout.buildDirectory.dir("tomcat"))
}

// Starts real Tomcat instances from throwaway git repositories and drives them through the MCP bridge.
tasks.register<JavaExec>("e2e") {
    dependsOn(unpackTomcat, tasks.jar)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.optona.multiserver.core.E2E"
    args(
        layout.buildDirectory.dir("tomcat/apache-tomcat-$tomcatVersion").get().asFile.absolutePath,
        tasks.jar.get().archiveFile.get().asFile.absolutePath,
        layout.buildDirectory.dir("e2e").get().asFile.absolutePath,
    )
}
