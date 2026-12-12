package com.hizeric.logincore.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reconciles the on-disk config with the keys bundled in the plugin jar.
 *
 * <p>Existing lines are preserved byte-for-byte (comments, ordering, operator values):
 * obsolete leaf lines are dropped, the {@code config-version} stamp is rewritten in place
 * (keeping any trailing comment), and missing keys are spliced in as text under their
 * parent section. The merged text is re-parsed and verified before anything is written;
 * if it cannot be produced safely the update is aborted loudly and the original file is
 * left untouched (never a silent full reserialize, which would lose comments).
 */
public final class ConfigUpdater {

    public record UpdateResult(boolean changed, int added, int removed) {}

    private static final List<String> OBSOLETE_PREFIXES = List.of("DataSource.", "settings.", "Security.");

    // Dead key: ALLOW was accepted but always denied; prune it (DENY semantics unchanged).
    private static final List<String> OBSOLETE_KEYS = List.of("on-lookup-failure");

    private static final Pattern KEY_LINE = Pattern.compile("^( *)([A-Za-z0-9_-]+)(\\s*):(.*)$");
    private static final DateTimeFormatter BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneOffset.UTC);

    /** A {@code key:} line located in a text view of a config (indent stack gives the full path). */
    private record Node(String path, String parentPath, String key, int indent, int line,
                        boolean header, boolean hasValue) {}

    private ConfigUpdater() {
    }

    public static UpdateResult reconcile(Path configFile, InputStream bundledDefaults, Logger logger) throws IOException {
        byte[] defaults = bundledDefaults.readAllBytes();
        YamlConfiguration bundled;
        try {
            bundled = parse(defaults);
        } catch (InvalidConfigurationException ex) {
            throw new IOException("Bundled config.yml is unparseable", ex);
        }

        if (!Files.exists(configFile)) {
            safeWrite(configFile, defaults, newBackupPath(configFile), logger);
            logger.info("No " + configFile.getFileName() + " found; wrote bundled defaults.");
            return new UpdateResult(true, 0, 0);
        }

        byte[] currentBytes = Files.readAllBytes(configFile);
        YamlConfiguration current;
        try {
            current = parse(currentBytes);
        } catch (InvalidConfigurationException ex) {
            Path backup = writeWithBackups(configFile, defaults, bundled.getInt("backups.keep", 5), logger);
            logger.warning("Could not parse " + configFile.getFileName() + "; restored bundled defaults from "
                + backup.getFileName() + ": " + ex.getMessage());
            return new UpdateResult(true, 0, 0);
        }

        List<String> removedPaths = new ArrayList<>();
        for (String key : current.getKeys(true)) {
            if (!current.isConfigurationSection(key) && isObsolete(key)) {
                if (OBSOLETE_KEYS.contains(key) && logger != null) {
                    logger.warning("Removing obsolete " + key + " key from " + configFile.getFileName()
                        + "; UNKNOWN lookups are always denied (there is no allow option).");
                }
                removedPaths.add(key);
            }
        }

        List<String> addedLeaves = new ArrayList<>();
        for (String key : bundled.getKeys(true)) {
            // contains() (not get()!=null) so an explicitly-set null value is preserved.
            if (!bundled.isConfigurationSection(key) && !current.contains(key)) {
                addedLeaves.add(key);
            }
        }

        int bundledVersion = bundled.getInt("config-version", 1);
        boolean stampNeedsUpdate =
            !(current.get("config-version") instanceof Integer version && version == bundledVersion);
        if (addedLeaves.isEmpty() && removedPaths.isEmpty() && !stampNeedsUpdate) {
            return new UpdateResult(false, 0, 0);
        }

        String merged = mergeText(configFile, new String(currentBytes, StandardCharsets.UTF_8), current,
            bundled, new String(defaults, StandardCharsets.UTF_8), removedPaths, addedLeaves,
            stampNeedsUpdate, bundledVersion, logger);
        if (merged == null) {
            return new UpdateResult(false, 0, 0);
        }
        YamlConfiguration mergedConfig;
        try {
            mergedConfig = parse(merged.getBytes(StandardCharsets.UTF_8));
        } catch (InvalidConfigurationException ex) {
            // mergeText already verified; this is unreachable in practice, but stay fail-safe.
            if (logger != null) {
                logger.severe("Aborting " + configFile.getFileName() + " update; merged config unparseable: "
                    + ex.getMessage());
            }
            return new UpdateResult(false, 0, 0);
        }

        writeWithBackups(configFile, merged.getBytes(StandardCharsets.UTF_8),
            mergedConfig.getInt("backups.keep", 5), logger);
        logger.info("Updated " + configFile.getFileName() + ": " + addedLeaves.size() + " key(s) added, "
            + removedPaths.size() + " obsolete key(s) removed.");
        return new UpdateResult(true, addedLeaves.size(), removedPaths.size());
    }

    static boolean isObsolete(String key) {
        if (OBSOLETE_KEYS.contains(key)) {
            return true;
        }
        for (String prefix : OBSOLETE_PREFIXES) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Splices the delta into the existing text. Returns the merged text, or {@code null} after
     * logging severe when a safe splice/verification is impossible (original left untouched).
     * Sections emptied by obsolete-leaf removal keep their (now empty) header line: removing the
     * header could orphan the comments around it, and an empty header is a harmless null value.
     */
    private static String mergeText(Path configFile, String originalText, YamlConfiguration current,
                                    YamlConfiguration bundled, String bundledText,
                                    List<String> removedPaths, List<String> addedLeaves,
                                    boolean stampNeedsUpdate, int bundledVersion, Logger logger) {
        String newline = originalText.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = splitLines(originalText);
        List<String> bundledLines = splitLines(bundledText);
        Map<String, Node> bundledByPath = byPath(parseNodes(bundledLines));

        // Stamp first (in place), then obsolete-line removal, then key insertion.
        if (stampNeedsUpdate && current.contains("config-version")) {
            Node stamp = byPath(parseNodes(lines)).get("config-version");
            if (stamp == null) {
                severe(logger, configFile, "config-version present but not locatable as a line");
                return null;
            }
            lines.set(stamp.line(), restamp(lines.get(stamp.line()), bundledVersion));
        }

        Set<Integer> removedLines = new HashSet<>();
        Map<String, Node> nodes = byPath(parseNodes(lines));
        for (String path : removedPaths) {
            Node node = nodes.get(path);
            if (node == null) {
                continue; // verification below fails safe if the line really survives
            }
            removedLines.add(node.line());
            // Drop any block children of the removed leaf (lists/maps under it), keeping
            // blank lines that separate the following sibling.
            List<Integer> pendingBlanks = new ArrayList<>();
            for (int i = node.line() + 1; i < lines.size(); i++) {
                String next = lines.get(i);
                if (next.isBlank()) {
                    pendingBlanks.add(i);
                } else if (indentOf(next) > node.indent()) {
                    removedLines.addAll(pendingBlanks);
                    pendingBlanks.clear();
                    removedLines.add(i);
                } else {
                    break;
                }
            }
        }
        List<String> merged = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!removedLines.contains(i)) {
                merged.add(lines.get(i));
            }
        }
        lines = merged;

        Map<String, List<String>> byParent = new LinkedHashMap<>();
        for (String leaf : addedLeaves) {
            byParent.computeIfAbsent(parentOf(leaf), parent -> new ArrayList<>()).add(leaf);
        }
        for (Map.Entry<String, List<String>> group : byParent.entrySet()) {
            if (!insertGroup(configFile, lines, group.getKey(), group.getValue(), current,
                bundled, bundledLines, bundledByPath, logger)) {
                return null;
            }
        }

        if (!lines.isEmpty() && !lines.get(lines.size() - 1).isEmpty()) {
            lines.add("");
        }
        String text = String.join(newline, lines);

        YamlConfiguration mergedConfig;
        try {
            mergedConfig = parse(text.getBytes(StandardCharsets.UTF_8));
        } catch (InvalidConfigurationException | IOException ex) {
            severe(logger, configFile, "merged config failed to parse (" + ex.getMessage() + ")");
            return null;
        }
        String problem = verify(mergedConfig, current, bundled, removedPaths, addedLeaves, bundledVersion);
        if (problem != null) {
            severe(logger, configFile, "merged config verification failed: " + problem);
            return null;
        }
        return text;
    }

    private static String verify(YamlConfiguration merged, YamlConfiguration current, YamlConfiguration bundled,
                                 List<String> removedPaths, List<String> addedLeaves, int bundledVersion) {
        for (String key : bundled.getKeys(true)) {
            if (!bundled.isConfigurationSection(key) && !merged.contains(key)) {
                return "bundled key " + key + " missing after merge";
            }
        }
        for (String key : addedLeaves) {
            if (!Objects.equals(bundled.get(key), merged.get(key))) {
                return "added key " + key + " has wrong value after merge";
            }
        }
        for (String key : current.getKeys(true)) {
            if (current.isConfigurationSection(key) || key.equals("config-version")) {
                continue;
            }
            if (removedPaths.contains(key)) {
                if (merged.contains(key)) {
                    return "obsolete key " + key + " survived merge";
                }
            } else if (!Objects.equals(current.get(key), merged.get(key))) {
                return "existing value of " + key + " changed by merge";
            }
        }
        for (String key : merged.getKeys(true)) {
            if (!merged.isConfigurationSection(key) && isObsolete(key)) {
                return "obsolete key " + key + " present after merge";
            }
        }
        if (!(merged.get("config-version") instanceof Integer version && version == bundledVersion)) {
            return "config-version stamp not updated";
        }
        return null;
    }

    /**
     * Inserts one parent group's leaves: under the existing section header when present, else
     * creates the missing header chain (at the end of the deepest existing ancestor, or EOF).
     * Returns false (after severe) when a needed section exists in the parsed config but has no
     * header line to splice into (e.g. flow style) — appending a second header would corrupt it.
     */
    private static boolean insertGroup(Path configFile, List<String> lines, String parent, List<String> leaves,
                                       YamlConfiguration current, YamlConfiguration bundled,
                                       List<String> bundledLines, Map<String, Node> bundledByPath, Logger logger) {
        List<Node> nodes = parseNodes(lines);
        Map<String, Node> byPath = byPath(nodes);

        Node target = null;
        String targetPath = "";
        List<String> missing = new ArrayList<>();
        if (!parent.isEmpty()) {
            String[] segments = parent.split("\\.");
            String prefix = "";
            for (String segment : segments) {
                prefix = prefix.isEmpty() ? segment : prefix + "." + segment;
                Node node = byPath.get(prefix);
                if (node != null && node.header()) {
                    target = node;
                    targetPath = prefix;
                } else if (current.contains(prefix)) {
                    severe(logger, configFile, "section " + prefix + " has no header line to splice into");
                    return false;
                }
            }
            // Missing chain = segments below the deepest existing header.
            boolean belowTarget = targetPath.isEmpty();
            prefix = "";
            for (String segment : segments) {
                prefix = prefix.isEmpty() ? segment : prefix + "." + segment;
                if (prefix.equals(targetPath)) {
                    belowTarget = true;
                } else if (belowTarget) {
                    missing.add(segment);
                }
            }
        }

        int baseIndent = target == null ? 0 : childIndent(nodes, target);
        List<String> insertion = new ArrayList<>();
        int indent = baseIndent;
        for (String segment : missing) {
            insertion.add(" ".repeat(indent) + segment + ":");
            indent += 2;
        }
        for (String leaf : leaves) {
            insertion.addAll(renderLeaf(leaf, indent, bundled, bundledLines, bundledByPath));
        }

        int position = target == null ? endOfDocument(lines) : blockEnd(lines, target);
        lines.addAll(position, insertion);
        return true;
    }

    /** Renders one added leaf: its bundled line (with bundled preceding comments) verbatim, re-indented. */
    private static List<String> renderLeaf(String path, int indent, YamlConfiguration bundled,
                                           List<String> bundledLines, Map<String, Node> bundledByPath) {
        Node node = bundledByPath.get(path);
        List<String> out = new ArrayList<>();
        String pad = " ".repeat(indent);
        if (node != null && node.hasValue()) {
            List<String> comments = new ArrayList<>();
            for (int i = node.line() - 1; i >= 0 && isComment(bundledLines.get(i)); i--) {
                comments.add(0, bundledLines.get(i));
            }
            for (String comment : comments) {
                out.add(pad + comment.stripLeading());
            }
            out.add(pad + bundledLines.get(node.line()).stripLeading());
            return out;
        }
        // Fallback (block values, nulls): render just this subtree with Bukkit, splice as text.
        YamlConfiguration subtree = new YamlConfiguration();
        subtree.set(path.substring(path.lastIndexOf('.') + 1), bundled.get(path));
        for (String line : subtree.saveToString().split("\n")) {
            if (!line.isEmpty()) {
                out.add(pad + line);
            }
        }
        return out;
    }

    /** Rewrites the value token on a {@code config-version: <v> [# comment]} line, preserving the rest. */
    private static String restamp(String line, int version) {
        int colon = line.indexOf(':');
        String head = line.substring(0, colon + 1);
        String rest = line.substring(colon + 1);
        int start = 0;
        while (start < rest.length() && rest.charAt(start) == ' ') {
            start++;
        }
        int end = start;
        while (end < rest.length() && !Character.isWhitespace(rest.charAt(end)) && rest.charAt(end) != '#') {
            end++;
        }
        if (end == start) {
            String comment = rest.substring(start);
            return head + rest.substring(0, start) + version + (comment.isEmpty() ? "" : " " + comment);
        }
        return head + rest.substring(0, start) + version + rest.substring(end);
    }

    private static List<Node> parseNodes(List<String> lines) {
        List<Node> nodes = new ArrayList<>();
        Deque<Node> stack = new ArrayDeque<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || isComment(line)) {
                continue;
            }
            Matcher matcher = KEY_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            int indent = matcher.group(1).length();
            while (!stack.isEmpty() && stack.peekLast().indent() >= indent) {
                stack.removeLast();
            }
            String parentPath = String.join(".", stack.stream().map(Node::key).toList());
            String key = matcher.group(2);
            String rest = matcher.group(4).trim();
            boolean hasValue = !rest.isEmpty() && !rest.startsWith("#");
            Node node = new Node(parentPath.isEmpty() ? key : parentPath + "." + key,
                parentPath, key, indent, i, !hasValue, hasValue);
            nodes.add(node);
            if (!hasValue) {
                stack.addLast(node);
            }
        }
        return nodes;
    }

    private static Map<String, Node> byPath(List<Node> nodes) {
        Map<String, Node> byPath = new HashMap<>();
        for (Node node : nodes) {
            byPath.putIfAbsent(node.path(), node);
        }
        return byPath;
    }

    private static int childIndent(List<Node> nodes, Node target) {
        for (Node node : nodes) {
            if (node.parentPath().equals(target.path())) {
                return node.indent();
            }
        }
        return target.indent() + 2;
    }

    /** First line after the target's block (blank/comment lines stay with the block), trailing blanks excluded. */
    private static int blockEnd(List<String> lines, Node target) {
        int i = target.line() + 1;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (!line.isBlank() && !isComment(line) && indentOf(line) <= target.indent()) {
                break;
            }
            i++;
        }
        while (i > target.line() + 1 && lines.get(i - 1).isBlank()) {
            i--;
        }
        return i;
    }

    private static int endOfDocument(List<String> lines) {
        int i = lines.size();
        while (i > 0 && lines.get(i - 1).isBlank()) {
            i--;
        }
        return i;
    }

    private static int indentOf(String line) {
        int indent = 0;
        while (indent < line.length() && line.charAt(indent) == ' ') {
            indent++;
        }
        return indent;
    }

    private static boolean isComment(String line) {
        return line.stripLeading().startsWith("#");
    }

    private static String parentOf(String path) {
        int dot = path.lastIndexOf('.');
        return dot < 0 ? "" : path.substring(0, dot);
    }

    private static List<String> splitLines(String text) {
        return new ArrayList<>(Arrays.asList(text.split("\r\n|\n", -1)));
    }

    private static void severe(Logger logger, Path configFile, String problem) {
        if (logger != null) {
            logger.severe("Aborting update of " + configFile.getFileName() + ": " + problem
                + ". Original file left unchanged.");
        }
    }

    /** Timestamped backup path ({@code config.yml.backup-yyyyMMdd-HHmmss}, {@code -001}… on collision). */
    static Path newBackupPath(Path file) {
        String stamp = BACKUP_STAMP.format(Instant.now());
        Path backup = file.resolveSibling(file.getFileName() + ".backup-" + stamp);
        int attempt = 0;
        while (Files.exists(backup)) {
            attempt++;
            backup = file.resolveSibling(file.getFileName() + ".backup-" + stamp
                + "-" + String.format("%03d", attempt));
        }
        return backup;
    }

    /** Writes via {@link #safeWrite} with a timestamped backup, then prunes to {@code keep} generations (0 = all). */
    private static Path writeWithBackups(Path file, byte[] contents, int keep, Logger logger) throws IOException {
        Path backup = newBackupPath(file);
        safeWrite(file, contents, backup, logger);
        pruneConfigBackups(file, keep, logger);
        return backup;
    }

    /**
     * Deletes oldest {@code <file>.backup-*} siblings beyond {@code keep} (0 = keep all).
     * Filenames carry sortable UTC timestamps, so name order is age order. Best-effort, like
     * {@code Storage.pruneBackups}: a failed delete warns and never fails startup.
     */
    static int pruneConfigBackups(Path file, int keep, Logger logger) {
        if (keep <= 0 || file == null) {
            return 0;
        }
        Path parent = file.toAbsolutePath().getParent();
        String prefix = file.getFileName() + ".backup-";
        List<Path> backups = new ArrayList<>();
        try (var stream = Files.list(parent)) {
            stream.filter(path -> path.getFileName().toString().startsWith(prefix))
                .sorted((left, right) -> right.getFileName().toString()
                    .compareTo(left.getFileName().toString()))
                .forEach(backups::add);
        } catch (IOException ex) {
            if (logger != null) {
                logger.warning("Could not list config backups for pruning: " + ex.getMessage());
            }
            return 0;
        }
        int deleted = 0;
        for (int i = keep; i < backups.size(); i++) {
            try {
                Files.deleteIfExists(backups.get(i));
                deleted++;
            } catch (IOException ex) {
                if (logger != null) {
                    logger.warning("Could not prune old config backup " + backups.get(i).getFileName()
                        + ": " + ex.getMessage());
                }
            }
        }
        return deleted;
    }

    /**
     * Writes through a same-directory temp file so a failed serialize/parse never damages the
     * original. The caller chooses the backup path so the legacy importer can keep a timestamped copy.
     */
    static void safeWrite(Path file, byte[] contents, Path backup, Logger logger) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, ".logincore-", ".tmp");
        try {
            Files.write(temp, contents);
            try {
                parse(Files.readAllBytes(temp));
            } catch (InvalidConfigurationException ex) {
                throw new IOException("Refusing to write unparseable YAML to " + file, ex);
            }
            if (Files.exists(file)) {
                Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException ex) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static YamlConfiguration parse(byte[] bytes) throws IOException, InvalidConfigurationException {
        YamlConfiguration config = new YamlConfiguration();
        // loadConfiguration(Reader) swallows parse errors, so load explicitly.
        config.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
        return config;
    }
}
