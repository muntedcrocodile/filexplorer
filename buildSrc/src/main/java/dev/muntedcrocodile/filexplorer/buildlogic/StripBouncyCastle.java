// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.buildlogic;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.work.DisableCachingByDefault;

/**
 * Removes the classes in bouncy-castle-removed.txt from Bouncy Castle's provider library. Gradle checks
 * the downloaded file against gradle/verification-metadata.xml before this runs.
 *
 * <p>Fails unless the file is the one that was reviewed, so that every update is reviewed again: a new
 * version can rename or move the classes, or add others that must not be shipped.
 * tools/ci/verify_bouncy_castle.py checks the finished APK.
 */
@DisableCachingByDefault(because = "Copying one archive is cheaper than a cache lookup")
public abstract class StripBouncyCastle implements TransformAction<TransformParameters.None> {
    /** SHA-256 of the reviewed bcprov-jdk18on-1.86.jar. */
    static final String REVIEWED_SHA256 = "2af190b300cbb0b35e248ccf5f4a06b6072030aeb3da7a98ec73abe5b4cb371f";

    @InputArtifact
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        File jar = getInputArtifact().get().getAsFile();
        try {
            byte[] content = Files.readAllBytes(jar.toPath());
            String sha256 = SoraNumbers.sha256(content);
            if (!sha256.equals(REVIEWED_SHA256)) {
                throw new GradleException("Bouncy Castle has changed: " + jar.getName() + " has SHA-256 " + sha256
                    + ". Review it as described in docs/development.md, then update StripBouncyCastle.");
            }
            strip(content, removedClasses(), outputs.file(jar.getName()));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot rewrite " + jar, e);
        }
    }

    /** Class names with slashes and without ".class". */
    static Set<String> removedClasses() throws IOException {
        Set<String> classes = new TreeSet<>();
        try (InputStream in = StripBouncyCastle.class.getResourceAsStream("/bouncy-castle-removed.txt");
                BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                if (!line.isBlank() && !line.startsWith("#") && !line.startsWith("[")) {
                    classes.add(line);
                }
            }
        }
        return classes;
    }

    static void strip(byte[] jar, Set<String> classes, File stripped) throws IOException {
        Set<String> missing = new TreeSet<>(classes);
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar));
                ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(stripped)))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                String name = entry.getName();
                // A multi-release jar can hold more copies of a class under META-INF/versions.
                String className = name.replaceFirst("^META-INF/versions/\\d+/", "").replaceFirst("\\.class$", "");
                if (name.endsWith(".class") && classes.contains(className)) {
                    missing.remove(className);
                    continue;
                }
                // The signature no longer matches the contents.
                if (name.matches("META-INF/[^/]+\\.(SF|RSA|DSA|EC)")) {
                    continue;
                }
                byte[] content = in.readAllBytes();
                if (name.equals("META-INF/MANIFEST.MF")) {
                    content = withoutDigests(content);
                }
                StripSoraNumbers.write(out, name, content);
            }
        }
        if (!missing.isEmpty()) {
            throw new GradleException("Bouncy Castle does not contain " + missing
                + ". Check whether they were renamed or moved, then update bouncy-castle-removed.txt.");
        }
    }

    /** Keeps the main section, which ends at the first empty line. The rest is one digest for each file. */
    private static byte[] withoutDigests(byte[] manifest) {
        String text = new String(manifest, StandardCharsets.ISO_8859_1);
        int end = text.indexOf("\r\n\r\n");
        return end < 0 ? manifest : Arrays.copyOf(manifest, end + 4);
    }
}
