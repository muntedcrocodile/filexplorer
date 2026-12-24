// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.buildlogic;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.Directory;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Checks every class that goes into the APK: there must be one Numbers class, and it must be
 * FileXplorer's. tools/ci/verify_sora_numbers.py checks the finished APK.
 */
@DisableCachingByDefault(because = "Only reads archives")
public abstract class VerifySoraNumbers extends DefaultTask {
    @Classpath
    public abstract ListProperty<RegularFile> getJars();

    @Classpath
    public abstract ListProperty<Directory> getDirectories();

    /** Records the SHA-256 of the packaged class. */
    @OutputFile
    public abstract RegularFileProperty getReport();

    @TaskAction
    public void verify() throws IOException {
        List<File> jars = new ArrayList<>();
        for (RegularFile jar : getJars().get()) {
            jars.add(jar.getAsFile());
        }
        List<File> directories = new ArrayList<>();
        for (Directory directory : getDirectories().get()) {
            directories.add(directory.getAsFile());
        }
        String sha256 = check(jars, directories);
        Files.writeString(getReport().get().getAsFile().toPath(), sha256 + "  " + SoraNumbers.CLASS_FILE + "\n");
    }

    static String check(List<File> jars, List<File> directories) throws IOException {
        List<String> places = new ArrayList<>();
        List<byte[]> classes = new ArrayList<>();
        for (File jar : jars) {
            try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(jar)))) {
                for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                    if (SoraNumbers.isClassFile(entry.getName())) {
                        places.add(jar.getPath());
                        classes.add(in.readAllBytes());
                    }
                }
            }
        }
        for (File directory : directories) {
            Path file = directory.toPath().resolve(SoraNumbers.CLASS_FILE);
            if (Files.exists(file)) {
                places.add(directory.getPath());
                classes.add(Files.readAllBytes(file));
            }
        }
        if (classes.size() != 1) {
            throw new GradleException("Expected " + SoraNumbers.CLASS_FILE + " once in the app, found it in " + places);
        }
        byte[] packaged = classes.get(0);
        String sha256 = SoraNumbers.sha256(packaged);
        if (sha256.equals(SoraNumbers.ORIGINAL_SHA256)) {
            throw new GradleException("The app contains Sora Editor's original Numbers class, from " + places);
        }
        // Class files store field names as plain bytes.
        if (!new String(packaged, StandardCharsets.ISO_8859_1).contains(SoraNumbers.REPLACEMENT_MARKER)) {
            throw new GradleException("The app's Numbers class is not FileXplorer's replacement: " + places);
        }
        return sha256;
    }
}
