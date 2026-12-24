// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.buildlogic;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.work.DisableCachingByDefault;

/**
 * Removes the Numbers class from the Sora Editor AAR. Gradle checks the downloaded AAR against
 * gradle/verification-metadata.xml before this runs. Other AARs pass through untouched.
 *
 * <p>Fails unless the class is there exactly once and is the one that the replacement was written for.
 */
@DisableCachingByDefault(because = "Copying one small archive is cheaper than a cache lookup")
public abstract class StripSoraNumbers implements TransformAction<StripSoraNumbers.Parameters> {
    public interface Parameters extends TransformParameters {
        /** File name of the Sora Editor AAR. */
        @Input
        Property<String> getAarName();
    }

    @InputArtifact
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        File aar = getInputArtifact().get().getAsFile();
        if (!aar.getName().equals(getParameters().getAarName().get())) {
            outputs.file(aar);
            return;
        }
        try {
            strip(aar, outputs.file(aar.getName()));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot rewrite " + aar, e);
        }
    }

    static void strip(File aar, File stripped) throws IOException {
        int jars = 0;
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(aar)));
                ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(stripped)))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                byte[] content = in.readAllBytes();
                if (entry.getName().equals("classes.jar")) {
                    jars++;
                    content = stripJar(content);
                }
                write(out, entry.getName(), content);
            }
        }
        if (jars != 1) {
            throw new GradleException("Expected one classes.jar in " + aar.getName() + ", found " + jars);
        }
    }

    private static byte[] stripJar(byte[] jar) throws IOException {
        int removed = 0;
        ByteArrayOutputStream stripped = new ByteArrayOutputStream(jar.length);
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar));
                ZipOutputStream out = new ZipOutputStream(stripped)) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                byte[] content = in.readAllBytes();
                if (!SoraNumbers.isClassFile(entry.getName())) {
                    write(out, entry.getName(), content);
                    continue;
                }
                removed++;
                String sha256 = SoraNumbers.sha256(content);
                if (!sha256.equals(SoraNumbers.ORIGINAL_SHA256)) {
                    throw new GradleException("Sora Editor's " + entry.getName() + " has changed (SHA-256 " + sha256
                        + "). Check that FileXplorer's replacement still does what Sora needs, then update SoraNumbers.");
                }
            }
        }
        if (removed != 1) {
            throw new GradleException("Expected " + SoraNumbers.CLASS_FILE + " once in Sora Editor, found " + removed
                + ". Check whether FileXplorer's replacement is still needed.");
        }
        return stripped.toByteArray();
    }

    /** Keeps the input's entry order. Fixed times and no compression give the same bytes on every machine. */
    private static void write(ZipOutputStream out, String name, byte[] content) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(content);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(content.length);
        entry.setCrc(crc.getValue());
        // Not 1 January 1980: Java stores that with an extra timestamp that depends on the time zone.
        entry.setTimeLocal(LocalDateTime.of(1980, 2, 1, 0, 0));
        out.putNextEntry(entry);
        out.write(content);
        out.closeEntry();
    }
}
