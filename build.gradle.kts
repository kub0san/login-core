import java.nio.charset.StandardCharsets

plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

// Dependency versions are single-sourced in gradle.properties.
// Bump paperApiVersion by re-reading maven-metadata.xml for
// io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT on repo.papermc.io and
// pinning its newest timestamped <value> (see gradle.properties comment).
val paperApiVersion = project.property("paperApiVersion").toString()
val paperTestApiVersion = project.property("paperTestApiVersion").toString()
val packeteventsVersion = project.property("packeteventsVersion").toString()
val junitVersion = project.property("junitVersion").toString()
val mockbukkitVersion = project.property("mockbukkitVersion").toString()
val sqliteVersion = project.property("sqliteVersion").toString()

// Full HEAD SHA for the jar manifest; "unknown" when this is not a git
// checkout (e.g. a source tarball) or rev-parse yields nothing.
val gitSha = if (file(".git").exists()) {
    providers.exec {
        commandLine("git", "rev-parse", "HEAD")
        setIgnoreExitValue(true)
    }.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }
} else {
    providers.provider { "unknown" }
}

dependencyLocking {
    // LENIENT (not STRICT): Gradle normalizes the pinned timestamped paper-api
    // snapshot to its base 1.21.11-R0.1-SNAPSHOT in the lockfile, and a STRICT
    // lock then rejects the timestamped request. LENIENT keeps every other
    // module locked while letting that one declaration resolve as pinned.
    lockMode = LockMode.LENIENT
    lockAllConfigurations()
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/maven-releases/")
}

base {
    archivesName.set("login-core")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly("com.github.retrooper:packetevents-spigot:$packeteventsVersion")
    // Provided by the Paper server at runtime; compile-only so the log filter can type
    // against log4j-core (paper-api only brings log4j-api). Keep in step with Paper's bundle.
    compileOnly("org.apache.logging.log4j:log4j-core:2.26.1")

    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    // MockBukkit v26.3 is built against Paper 26.3 and refuses to boot on the 1.21.11
    // registry, so test code compiles and runs on 26.3 while the shipped plugin still
    // compiles against the 1.21.11 floor above.
    testImplementation("io.papermc.paper:paper-api:$paperTestApiVersion")
    testImplementation("com.github.retrooper:packetevents-spigot:$packeteventsVersion")
    testImplementation("org.mockbukkit.mockbukkit:mockbukkit-v26.3:$mockbukkitVersion")
    testImplementation("org.apache.logging.log4j:log4j-core:2.26.1")
    testImplementation("io.netty:netty-transport:4.2.22.Final")
    testImplementation("io.netty:netty-codec:4.2.22.Final")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitVersion")
    testRuntimeOnly("com.google.code.gson:gson:2.15.0")
    testRuntimeOnly("org.xerial:sqlite-jdbc:$sqliteVersion")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks {
    withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
    }

    // No shadowJar: nothing is shaded (sqlite arrives via plugin.yml libraries:,
    // packetevents/log4j are server-provided), so the plain jar is the shipped
    // artifact at build/libs/login-core-<version>.jar.

    // Guard against silent source corruption. Windows PowerShell 5.1 writes files as
    // ASCII by default, which turns characters like the section sign into '?' and
    // quietly breaks regexes and message formatting. Any source file that is not
    // valid UTF-8, or that contains the replacement character, fails the build.
    register("checkSourceEncoding") {
        group = "verification"
        description = "Fails the build if any main/test source or resource file (.java, .yml, .yaml, .md, .properties, .json, .txt) is not valid UTF-8."
        val sourceDirs = listOf("src/main/java", "src/main/resources", "src/test/java", "src/test/resources")
        val files = sourceDirs.map { dir ->
            fileTree(dir) { include("**/*.java", "**/*.yml", "**/*.yaml", "**/*.md", "**/*.properties", "**/*.json", "**/*.txt") }
        }
        inputs.files(files)
        outputs.upToDateWhen { false }
        doLast {
            val utf8 = StandardCharsets.UTF_8
            val problems = mutableListOf<String>()
            files.flatMap { it.files }.forEach { file ->
                val bytes = file.readBytes()
                // Decoding invalid UTF-8 yields U+FFFD, so this single check catches both
                // malformed byte sequences and literal replacement characters already in the file.
                val text = String(bytes, utf8)
                if (text.contains('\uFFFD')) {
                    problems += "${file.path} is not valid UTF-8 or contains the replacement character (U+FFFD)"
                }
            }
            if (problems.isNotEmpty()) {
                problems.forEach { logger.error(it) }
                throw GradleException("Source encoding check failed:\n" + problems.joinToString("\n"))
            }
        }
    }

    named("check") { dependsOn("checkSourceEncoding") }

    named<org.gradle.api.tasks.bundling.Jar>("jar") {
        dependsOn("checkSourceEncoding")
        inputs.property("gitSha", gitSha)
        manifest {
            attributes(mapOf<String, Any>("Git-Sha" to gitSha))
        }
    }

    test {
        useJUnitPlatform()
    }

    // Server baselines (exact, as pinned here): compile floor is the timestamped
    // paperApiVersion in gradle.properties (1.21.11-R0.1-20260511.115010-91);
    // the test lane compiles/runs against paperTestApiVersion
    // (26.3.build.273-stable). The runServer/runServer264/runServer2641 lanes below FLOAT:
    // minecraftVersion("26.3"/"26.4"/"26.4.1") resolves the latest patch build of that
    // Minecraft version at download time, so the exact server jar depends on
    // when it was fetched -- "which build is deployed" is answered by the jar
    // manifest Git-Sha (code) plus this note (lanes), not by a server pin.
    runServer {
        minecraftVersion("26.3")
        jvmArgs("-Xms2G", "-Xmx2G")
        pluginJars(named("jar"))
    }

    register<xyz.jpenilla.runpaper.task.RunServer>("runServer264") {
        minecraftVersion("26.4")
        jvmArgs("-Xms2G", "-Xmx2G")
        systemProperty("com.mojang.eula.agree", true)
        pluginJars(named("jar"))
    }

    register<xyz.jpenilla.runpaper.task.RunServer>("runServer2641") {
        minecraftVersion("26.4.1")
        jvmArgs("-Xms2G", "-Xmx2G")
        systemProperty("com.mojang.eula.agree", true)
        pluginJars(named("jar"))
    }

    // Production-floor smoke lane: boots the exact Paper baseline the plugin targets
    // (api-version 1.21.11) with the built jar. Its own run directory and port so it can
    // never mix worlds or collide with the 26.3/26.4 dev lanes.
    register<xyz.jpenilla.runpaper.task.RunServer>("runServer1211") {
        minecraftVersion("1.21.11")
        runDirectory(file("run-1.21.11"))
        jvmArgs("-Xms1G", "-Xmx2G")
        args("--port", "25567", "--online-mode", "false")
        systemProperty("com.mojang.eula.agree", true)
        pluginJars(named("jar"))
    }

    processResources {
        // plugin.yml is the only expanded file; its only ${} tokens are
        // ${version} and ${sqliteVersion} (single-sourced from gradle.properties).
        val props = mapOf("version" to version, "sqliteVersion" to sqliteVersion)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
