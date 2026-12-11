/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.core.service.migration.aggregation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Archives the standalone changesets that shipped in a release, once the aggregated changelogs replace them.
 * <p>
 * Starting from {@code db.changelog-master.xml}, it follows every {@code <include>} through the master changelogs of
 * {@code fineract-provider} and the modules, and archives:
 * <ul>
 * <li>every changelog file that has changesets (not includes) and was in the release, that is in the given git ref (for
 * example the {@code 1.17.0} tag), so changesets added after the release stay where they are;</li>
 * <li>the changelogs included only for the {@code initial_switch} context, with everything they include;</li>
 * <li>the extra directories given (by default the {@code upgrades/} changelogs, which nothing includes).</li>
 * </ul>
 * It keeps the master changelogs as include points (their includes of archived files are removed, line by line, so the
 * rest of the file stays as it is), the {@code includeAll} of the custom changelogs, and every changelog that has a
 * fixed {@code logicalFilePath}: the release markers, the guard and the aggregated changelogs themselves.
 * <p>
 * An archived file keeps its content and its path below {@code src/main/resources}, under the archive directory of its
 * own module (by default {@code src/archive}, outside the jar, so Liquibase can't load it by mistake; a moved changeset
 * would count as a new one and run again).
 * <p>
 * Without {@code apply} it only prints what it would do. Arguments:
 * {@code <repository root> <release git ref|-> <archive dir> <extra dirs, comma separated|default|-> <apply: true|false>}.
 */
public final class ChangelogArchiver {

    private static final Logger LOG = LoggerFactory.getLogger(ChangelogArchiver.class);

    static final String RESOURCES = "src/main/resources";
    static final String MASTER_CHANGELOG = "fineract-provider/" + RESOURCES + "/db/changelog/db.changelog-master.xml";
    static final String DEFAULT_EXTRA_DIRS = "fineract-provider/" + RESOURCES + "/db/changelog/tenant/upgrades,fineract-provider/"
            + RESOURCES + "/db/changelog/tenant-store/upgrades";

    private static final Pattern INCLUDE = Pattern.compile("<include\\s[^>]*?/>");
    private static final Pattern ATTRIBUTE = Pattern.compile("([A-Za-z]+)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern INITIAL_SWITCH_ONLY = Pattern.compile("(?<![!\\w])initial_switch\\b");
    private static final Pattern LOGICAL_FILE_PATH = Pattern.compile("<databaseChangeLog\\b[^>]*\\blogicalFilePath\\s*=", Pattern.DOTALL);

    private ChangelogArchiver() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("Usage: ChangelogArchiver <repository root> <release git ref|-> <archive dir> "
                    + "<extra dirs, comma separated|default|-> <apply: true|false>");
        }
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        Set<String> releaseFiles = "-".equals(args[1]) ? null : filesInGitRef(root, args[1]);
        String extra = "default".equals(args[3]) ? DEFAULT_EXTRA_DIRS : args[3];
        List<String> extraDirs = "-".equals(extra) ? List.of() : List.of(extra.split(","));
        Plan plan = plan(root, releaseFiles, args[2], extraDirs);
        LOG.info("Archive plan:\n{}", plan.describe(root));
        if (Boolean.parseBoolean(args[4])) {
            plan.apply();
            LOG.info("Done. Check it with: git add -A && git diff --cached -M --stat");
        } else {
            LOG.info("Dry run, nothing changed. Run again with -ParchiveApply=true to move the files.");
        }
    }

    /**
     * The changelog moves and include removals, in the order they were found.
     */
    record Plan(Map<Path, Path> moves, Map<Path, List<String>> removedIncludes, List<Path> kept) {

        String describe(Path root) {
            StringBuilder text = new StringBuilder();
            Map<String, Integer> perDirectory = new TreeMap<>();
            moves.keySet().forEach(file -> perDirectory.merge(root.relativize(file.getParent()).toString(), 1, Integer::sum));
            text.append("Files to archive: ").append(moves.size()).append('\n');
            perDirectory.forEach((directory, count) -> text.append("  ").append(count).append("  ").append(directory).append('\n'));
            text.append("Include lines to remove: ").append(removedIncludes.values().stream().mapToInt(List::size).sum()).append('\n');
            removedIncludes.forEach(
                    (master, lines) -> text.append("  ").append(lines.size()).append("  ").append(root.relativize(master)).append('\n'));
            text.append("Reached but kept (not in the release, or a fixed logicalFilePath): ").append(kept.size()).append('\n');
            kept.forEach(file -> text.append("  ").append(root.relativize(file)).append('\n'));
            return text.toString();
        }

        void apply() throws IOException {
            for (Map.Entry<Path, List<String>> entry : removedIncludes.entrySet()) {
                List<String> lines = new ArrayList<>(Files.readAllLines(entry.getKey(), StandardCharsets.UTF_8));
                for (String line : entry.getValue()) {
                    if (!lines.remove(line)) {
                        throw new IllegalStateException("Line not found in " + entry.getKey() + ": " + line);
                    }
                }
                Files.writeString(entry.getKey(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
            }
            for (Map.Entry<Path, Path> move : moves.entrySet()) {
                Files.createDirectories(move.getValue().getParent());
                Files.move(move.getKey(), move.getValue());
            }
        }
    }

    static Plan plan(Path root, Set<String> releaseFiles, String archiveDir, List<String> extraDirs) throws IOException {
        if (Path.of(archiveDir).normalize().startsWith(RESOURCES)) {
            throw new IllegalArgumentException("The archive must be outside " + RESOURCES
                    + ", or Liquibase could load an archived changelog again as a new one: " + archiveDir);
        }
        List<Path> resourceRoots = resourceRoots(root);
        Map<Path, Path> moves = new LinkedHashMap<>();
        Map<Path, List<String>> removedIncludes = new LinkedHashMap<>();
        Set<Path> kept = new LinkedHashSet<>();
        Context context = new Context(root, releaseFiles, archiveDir, resourceRoots, moves, removedIncludes, kept);
        walk(context, root.resolve(MASTER_CHANGELOG), false, new LinkedHashSet<>());
        for (String extraDir : extraDirs) {
            Path directory = root.resolve(extraDir.trim()).normalize();
            if (!Files.isDirectory(directory)) {
                throw new IllegalArgumentException("No directory " + directory);
            }
            try (Stream<Path> files = Files.walk(directory)) {
                files.filter(file -> Files.isRegularFile(file) && !moves.containsKey(file)).sorted()
                        .forEach(file -> moves.put(file, archivePath(root, file, archiveDir)));
            }
        }
        for (Path target : moves.values()) {
            if (Files.exists(target)) {
                throw new IllegalStateException("Already in the archive: " + target);
            }
        }
        return new Plan(moves, removedIncludes, new ArrayList<>(kept));
    }

    /**
     * Visits one changelog: a master (a changelog with includes) has its includes followed, any other changelog is
     * archived if it was in the release.
     */
    private record Context(Path root, Set<String> releaseFiles, String archiveDir, List<Path> resourceRoots, Map<Path, Path> moves,
            Map<Path, List<String>> removedIncludes, Set<Path> kept) {
    }

    private static void walk(Context context, Path changelog, boolean initialSwitchOnly, Set<Path> visited) throws IOException {
        Path root = context.root();
        Set<String> releaseFiles = context.releaseFiles();
        Map<Path, Path> moves = context.moves();
        if (!visited.add(changelog)) {
            throw new IllegalStateException("Included more than once: " + changelog);
        }
        String content = Files.readString(changelog, StandardCharsets.UTF_8);
        boolean archived = initialSwitchOnly || (!LOGICAL_FILE_PATH.matcher(content).find()
                && (releaseFiles == null || releaseFiles.contains(root.relativize(changelog).toString().replace('\\', '/'))));
        List<String> includeLines = includeLines(content);
        if (includeLines.isEmpty()) {
            if (archived) {
                moves.put(changelog, archivePath(root, changelog, context.archiveDir()));
            } else {
                context.kept().add(changelog);
            }
            return;
        }
        for (String line : includeLines) {
            Matcher include = INCLUDE.matcher(line);
            include.find();
            Map<String, String> attributes = attributes(include.group());
            Path target = resolve(changelog, attributes, context.resourceRoots());
            boolean targetInitialSwitchOnly = initialSwitchOnly
                    || INITIAL_SWITCH_ONLY.matcher(attributes.getOrDefault("context", "")).find();
            walk(context, target, targetInitialSwitchOnly, visited);
            if (moves.containsKey(target) && !initialSwitchOnly) {
                context.removedIncludes().computeIfAbsent(changelog, file -> new ArrayList<>()).add(line);
            }
        }
        if (initialSwitchOnly) {
            moves.put(changelog, archivePath(root, changelog, context.archiveDir()));
        }
    }

    /**
     * The lines of a changelog that hold an {@code <include>}, outside comments. Each include must be on a line of its
     * own, so the line can be removed without touching the rest of the file.
     */
    static List<String> includeLines(String content) {
        List<String> lines = new ArrayList<>();
        boolean inComment = false;
        for (String line : content.split("\n", -1)) {
            String code = line;
            if (inComment) {
                int end = code.indexOf("-->");
                if (end < 0) {
                    continue;
                }
                code = code.substring(end + 3);
                inComment = false;
            }
            code = code.replaceAll("<!--.*?-->", "");
            int start = code.indexOf("<!--");
            if (start >= 0) {
                code = code.substring(0, start);
                inComment = true;
            }
            if (code.contains("<include ") || code.contains("<include\t") || code.trim().equals("<include")) {
                Matcher include = INCLUDE.matcher(code);
                if (!include.find() || !code.replace(include.group(), "").isBlank()) {
                    throw new IllegalStateException("An <include> must be alone on its line: " + line);
                }
                lines.add(line);
            }
        }
        return lines;
    }

    static Map<String, String> attributes(String element) {
        Map<String, String> attributes = new LinkedHashMap<>();
        Matcher attribute = ATTRIBUTE.matcher(element);
        while (attribute.find()) {
            attributes.put(attribute.group(1), attribute.group(2));
        }
        return attributes;
    }

    /**
     * The file an include points at: next to the including changelog with {@code relativeToChangelogFile}, otherwise a
     * classpath path, looked up in the {@code src/main/resources} of every module.
     */
    private static Path resolve(Path changelog, Map<String, String> attributes, List<Path> resourceRoots) {
        String file = attributes.get("file");
        if (file == null) {
            throw new IllegalStateException("Include without a file in " + changelog);
        }
        if (Boolean.parseBoolean(attributes.get("relativeToChangelogFile"))) {
            Path target = changelog.getParent().resolve(file).normalize();
            if (!Files.isRegularFile(target)) {
                throw new IllegalStateException("Included file not found: " + target);
            }
            return target;
        }
        String classpathPath = file.replaceFirst("^classpath:", "").replaceFirst("^/+", "");
        List<Path> matches = resourceRoots.stream().map(resourceRoot -> resourceRoot.resolve(classpathPath)).filter(Files::isRegularFile)
                .toList();
        if (matches.size() != 1) {
            throw new IllegalStateException("Expected one module with " + classpathPath + ", found " + matches);
        }
        return matches.get(0);
    }

    private static List<Path> resourceRoots(Path root) throws IOException {
        try (Stream<Path> modules = Files.list(root)) {
            return modules.map(module -> module.resolve(RESOURCES)).filter(Files::isDirectory).sorted().toList();
        }
    }

    /**
     * Where a file goes: the same path below the archive directory of its module as it had below
     * {@code src/main/resources}.
     */
    static Path archivePath(Path root, Path file, String archiveDir) {
        Path relative = root.relativize(file);
        int resources = relative.toString().replace('\\', '/').indexOf("/" + RESOURCES + "/");
        if (resources < 0) {
            throw new IllegalStateException("Not in a " + RESOURCES + " directory: " + file);
        }
        Path module = root.resolve(relative.toString().substring(0, resources));
        return module.resolve(archiveDir).resolve(module.resolve(RESOURCES).relativize(file));
    }

    /**
     * The files in a git ref, relative to the repository root.
     */
    static Set<String> filesInGitRef(Path root, String ref) throws IOException, InterruptedException {
        Process git = new ProcessBuilder("git", "-C", root.toString(), "ls-tree", "-r", "--name-only", ref).redirectErrorStream(true)
                .start();
        String output;
        try (InputStream in = git.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (git.waitFor() != 0) {
            throw new IllegalArgumentException("git ls-tree " + ref + " failed: " + output);
        }
        return new LinkedHashSet<>(List.of(output.split("\n")));
    }
}
