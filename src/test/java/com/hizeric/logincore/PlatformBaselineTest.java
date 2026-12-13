package com.hizeric.logincore;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Baseline pins asserted through parsers rather than raw line text (issue #33): the
 * descriptor is read by Bukkit's {@link PluginDescriptionFile} (the same parse a server
 * performs, after {@code processResources} expansion), version pins are read as parsed
 * {@link Properties}, and the CI workflow is read as YAML. The build script itself is
 * still text-checked for its property references, because no unit test can execute the
 * Gradle model — the pins those references resolve to are asserted parsed, above.
 */
class PlatformBaselineTest {

    @Test
    void pluginYmlDeclaresTargetApiVersionAndExpandedLibraries() throws Exception {
        PluginDescriptionFile description = loadDescriptor();
        assertEquals("1.21.11", description.getAPIVersion(),
            "plugin.yml must declare api-version 1.21.11 (parsed by PluginDescriptionFile)");

        Properties props = loadProperties();
        String sqlite = props.getProperty("sqliteVersion");
        assertNotNull(sqlite, "gradle.properties must define sqliteVersion");
        assertTrue(description.getLibraries().contains("org.xerial:sqlite-jdbc:" + sqlite),
            "the expanded descriptor library must be sqlite-jdbc at the gradle.properties version, got "
                + description.getLibraries());
        assertTrue(description.getLibraries().stream().noneMatch(library -> library.contains("${")),
            "no unexpanded ${} token may reach the descriptor: " + description.getLibraries());
    }

    @Test
    void gradlePropertiesPinTheBaselineVersions() throws IOException {
        Properties props = loadProperties();
        assertEquals("1.21.11-R0.1-20260511.115010-91", props.getProperty("paperApiVersion"),
            "gradle.properties must pin the timestamped paper-api build");
        assertEquals("2.15.0", props.getProperty("packeteventsVersion"));
        assertEquals("6.1.3", props.getProperty("junitVersion"));
        assertEquals("4.134.0", props.getProperty("mockbukkitVersion"));
        assertEquals("3.54.1.0", props.getProperty("sqliteVersion"));
        assertEquals("com.hizeric.logincore", props.getProperty("group"));
    }

    @Test
    void buildScriptConsumesPinnedPropertiesAndLocksDependencies() throws IOException {
        var build = Files.readString(Path.of("build.gradle.kts"), StandardCharsets.UTF_8);
        // These are declarations in a build script (no runtime model to query from a unit
        // test); the exact values they resolve to are pinned in gradlePropertiesPinTheBaselineVersions.
        assertTrue(build.contains("paper-api:$paperApiVersion"),
            "build.gradle.kts must compile against paper-api via $paperApiVersion, never a literal");
        assertTrue(build.contains("packetevents-spigot:$packeteventsVersion"),
            "build.gradle.kts must use packetevents-spigot via $packeteventsVersion");
        assertTrue(build.contains("mockbukkit-v26.3:$mockbukkitVersion"),
            "build.gradle.kts must test against mockbukkit via $mockbukkitVersion");
        assertFalse(build.contains("codemc.org"),
            "build.gradle.kts must not declare the dead codemc.org repository");
        assertTrue(build.contains("lockAllConfigurations()"),
            "build.gradle.kts must enforce dependency locking");
        assertTrue(Files.exists(Path.of("gradle.lockfile")),
            "gradle.lockfile must exist (dependency locking)");
    }

    @Test
    void ciWorkflowBuildsWithJava25() throws Exception {
        Path workflow = Path.of(".github/workflows/ci.yml");
        assertTrue(Files.exists(workflow), "CI workflow must exist at .github/workflows/ci.yml");
        YamlConfiguration yaml = new YamlConfiguration();
        try (InputStreamReader reader = new InputStreamReader(Files.newInputStream(workflow), StandardCharsets.UTF_8)) {
            yaml.load(reader);
        }
        boolean buildsWithJava25 = false;
        boolean runsGradleBuild = false;
        for (Map<?, ?> step : yaml.getMapList("jobs.build-and-test.steps")) {
            String uses = String.valueOf(step.get("uses"));
            if (uses.contains("setup-java") && step.get("with") instanceof Map<?, ?> with
                    && "25".equals(String.valueOf(with.get("java-version")))) {
                buildsWithJava25 = true;
            }
            if (String.valueOf(step.get("run")).contains("./gradlew build")) {
                runsGradleBuild = true;
            }
        }
        assertTrue(buildsWithJava25, "CI workflow must set up Java 25 via setup-java");
        assertTrue(runsGradleBuild, "CI workflow must run ./gradlew build");
    }

    private static PluginDescriptionFile loadDescriptor() throws Exception {
        try (InputStream resource = PlatformBaselineTest.class.getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(resource, "plugin.yml must be on the test classpath (processResources output)");
            return new PluginDescriptionFile(resource);
        }
    }

    private static Properties loadProperties() throws IOException {
        Properties props = new Properties();
        try (InputStreamReader reader = new InputStreamReader(
                Files.newInputStream(Path.of("gradle.properties")), StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        return props;
    }
}
