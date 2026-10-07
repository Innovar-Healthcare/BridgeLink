/*
 * Copyright (c) Mirth Corporation. All rights reserved.
 *
 * http://www.mirthcorp.com
 *
 * The software in this package is published under the terms of the MPL license a copy of which has
 * been included with this distribution in the LICENSE.txt file.
 */

package com.mirth.connect.seams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * IRT-2628 / D-11: keeps the named SUN SecureRandom algorithm out of the production source trees.
 *
 * <p>Red Hat Java FIPS mode removes every SecureRandom service of the SUN provider, so a named
 * lookup of the SHA1PRNG algorithm fails there and broke password set and change (public issues
 * #135 and #204). Production code uses {@code new SecureRandom()}, which resolves to whatever the
 * JVM provides. This guard stops the literal coming back through a cherry-pick or a merge.
 *
 * <p>Matching is case-insensitive because JCA algorithm lookups are. It scans every file, comments
 * included, under the four production source roots. The allow-list is explicit and empty; adding to
 * it is a reviewed change. Other crypto literals are out of scope for this guard in this phase.
 *
 * <p>The scan roots are resolved against the working directory, which the ant junit task sets to
 * {@code server/}. A wrong working directory fails the test instead of skipping it, so the guard
 * cannot pass without having looked at anything.
 */
public class CryptoLiteralSourceGuardTest {

    /** Production source roots, relative to server/ (the test JVM's working directory). */
    private static final List<String> SCAN_ROOTS = List.of("src", "../donkey/src", "../client/src", "../command/src");

    /** The algorithm name that must not appear in any scanned file, in any letter case. */
    private static final String FORBIDDEN_LITERAL = "SHA1PRNG";

    /** Repo-relative paths (forward slashes) exempt from the scan. Empty today (D-11). */
    private static final Set<String> ALLOW_LIST = Set.of();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void noForbiddenCryptoLiteralInProductionSources() throws IOException {
        Path repoRoot = Paths.get("..").toAbsolutePath().normalize();

        List<Path> roots = new ArrayList<>();
        for (String rootName : SCAN_ROOTS) {
            Path root = Paths.get(rootName).toAbsolutePath().normalize();
            assertTrue(root + " must exist; the guard runs with server/ as its working directory", Files.isDirectory(root));
            assertTrue(root + " must contain at least one file", countFiles(root) > 0);
            roots.add(root);
        }

        List<String> offenders = findOffenders(repoRoot, roots, FORBIDDEN_LITERAL, ALLOW_LIST);

        assertTrue("Forbidden literal found (use new SecureRandom() instead): " + offenders, offenders.isEmpty());
    }

    @Test
    public void scannerFlagsPlantedLiteralInAnyCaseAndHonoursAllowList() throws IOException {
        Path tmpRepo = tmp.newFolder("repo").toPath();
        Path root = tmpRepo.resolve("root");

        Path planted = root.resolve("a/Planted.java");
        Path clean = root.resolve("b/Clean.java");
        Path allowed = root.resolve("c/Allowed.java");
        Files.createDirectories(planted.getParent());
        Files.createDirectories(clean.getParent());
        Files.createDirectories(allowed.getParent());

        Files.write(planted, "// legacy: sha1prng was used here\nclass Planted {}\n".getBytes(StandardCharsets.UTF_8));
        Files.write(clean, "class Clean { Object o = new java.security.SecureRandom(); }\n".getBytes(StandardCharsets.UTF_8));
        Files.write(allowed, "class Allowed { String a = \"SHA1PRNG\"; }\n".getBytes(StandardCharsets.UTF_8));

        String plantedRel = "root/a/Planted.java";
        String allowedRel = "root/c/Allowed.java";

        List<String> offenders = findOffenders(tmpRepo, List.of(root), FORBIDDEN_LITERAL, Set.of(allowedRel));

        assertEquals(List.of(plantedRel), offenders);
    }

    /**
     * Returns the sorted repo-relative paths (forward slashes) of every regular file under the
     * given roots whose content contains the literal, ignoring case, and which is not allow-listed.
     * Content is decoded as ISO-8859-1 so every byte sequence maps to characters and binary files
     * cannot make the scan throw.
     */
    static List<String> findOffenders(Path repoRoot, List<Path> roots, String literal, Set<String> allowList) throws IOException {
        String needle = literal.toLowerCase(Locale.ROOT);
        List<String> offenders = new ArrayList<>();

        for (Path root : roots) {
            try (Stream<Path> files = Files.walk(root)) {
                List<Path> regular = new ArrayList<>();
                files.filter(Files::isRegularFile).forEach(regular::add);

                for (Path file : regular) {
                    String relative = repoRoot.relativize(file).toString().replace('\\', '/');
                    if (allowList.contains(relative)) {
                        continue;
                    }
                    String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                    if (content.toLowerCase(Locale.ROOT).contains(needle)) {
                        offenders.add(relative);
                    }
                }
            }
        }

        Collections.sort(offenders);
        return offenders;
    }

    /** Number of regular files under the root. */
    static int countFiles(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return (int) files.filter(Files::isRegularFile).count();
        }
    }
}
