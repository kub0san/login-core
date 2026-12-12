package com.hizeric.logincore;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformBaselineTest {

    @Test
    void pluginYmlDeclaresTargetApiVersion() throws IOException {
        var lines = Files.readAllLines(Path.of("src/main/resources/plugin.yml"), StandardCharsets.UTF_8);
        assertTrue(lines.stream().anyMatch(line -> line.trim().equals("api-version: '1.21.11'")),
                "plugin.yml must declare api-version: '1.21.11'");
    }

    @Test
    void buildGradleTargetsPaperAndMockBukkitBaseline() throws IOException {
        var build = Files.readString(Path.of("build.gradle.kts"), StandardCharsets.UTF_8);
        var props = Files.readString(Path.of("gradle.properties"), StandardCharsets.UTF_8);
        // Versions are single-sourced in gradle.properties; build.gradle.kts must
        // reference the properties, never a literal (mutable SNAPSHOT included).
        assertTrue(build.contains("paper-api:$paperApiVersion"),
                "build.gradle.kts must compile against paper-api via $paperApiVersion");
        assertTrue(build.contains("packetevents-spigot:$packeteventsVersion"),
                "build.gradle.kts must use packetevents-spigot via $packeteventsVersion");
        assertTrue(build.contains("mockbukkit-v26.3:$mockbukkitVersion"),
                "build.gradle.kts must test against mockbukkit via $mockbukkitVersion");
        assertTrue(props.contains("paperApiVersion=1.21.11-R0.1-20260511.115010-91"),
                "gradle.properties must pin the timestamped paper-api build");
        assertTrue(props.contains("packeteventsVersion=2.15.0"),
                "gradle.properties must carry packeteventsVersion=2.15.0");
        assertTrue(props.contains("junitVersion=6.1.3"),
                "gradle.properties must carry junitVersion=6.1.3");
        assertTrue(props.contains("mockbukkitVersion=4.134.0"),
                "gradle.properties must carry mockbukkitVersion=4.134.0");
        assertTrue(props.contains("sqliteVersion=3.54.1.0"),
                "gradle.properties must carry sqliteVersion=3.54.1.0");
        assertTrue(props.contains("group=com.hizeric.logincore"),
                "gradle.properties group must be com.hizeric.logincore");
        assertTrue(!build.contains("codemc.org"),
                "build.gradle.kts must not declare the dead codemc.org repository");
        assertTrue(build.contains("lockAllConfigurations()"),
                "build.gradle.kts must enforce dependency locking");
    }

    @Test
    void lockfileExistsAndPluginYmlSqliteIsSingleSourced() throws IOException {
        assertTrue(Files.exists(Path.of("gradle.lockfile")),
                "gradle.lockfile must exist (dependency locking)");
        var pluginYml = Files.readString(Path.of("src/main/resources/plugin.yml"), StandardCharsets.UTF_8);
        assertTrue(pluginYml.contains("org.xerial:sqlite-jdbc:${sqliteVersion}"),
                "plugin.yml sqlite version must expand from gradle.properties sqliteVersion");
        assertTrue(!pluginYml.contains("sqlite-jdbc:3.54.1.0"),
                "plugin.yml must not hardcode the sqlite version");
    }

    @Test
    void ciWorkflowBuildsWithJava25() throws IOException {
        var workflow = Path.of(".github/workflows/ci.yml");
        assertTrue(Files.exists(workflow), "CI workflow must exist at .github/workflows/ci.yml");
        var content = Files.readString(workflow, StandardCharsets.UTF_8);
        assertTrue(content.contains("./gradlew build"),
                "CI workflow must run ./gradlew build");
        assertTrue(content.contains("java-version: '25'"),
                "CI workflow must set up Java 25");
    }
}
