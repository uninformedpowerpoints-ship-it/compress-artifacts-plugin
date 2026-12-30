// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.BuildListener;
import hudson.model.StreamBuildListener;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class Zip64EntryCountTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    // Cross the 16-bit count without a multi-gigabyte workspace.
    static final int INITIAL_COUNT = 65534;

    @Test public void appendAcrossEntryCountLimitThenUpdateAgain() throws Exception {
        File archive = new File(tmp.getRoot(), "archive.zip");
        Path work = tmp.newFolder("workspace").toPath();
        BuildListener listener = new StreamBuildListener(System.out, StandardCharsets.UTF_8);
        Launcher launcher = new Launcher.LocalLauncher(listener);
        FilePath workspace = new FilePath(work.toFile());

        seed(archive);

        Files.writeString(work.resolve("a"), "first");
        Files.writeString(work.resolve("b"), "second");
        ZipStorage.archive(archive, workspace, launcher, listener, Map.of("items/a", "a", "items/b", "b"));
        try (ZipFile zip = new ZipFile(archive)) {
            assertEquals(INITIAL_COUNT + 2, zip.size());
            assertContent(zip, "items/a", "first");
            assertContent(zip, "items/b", "second");
        }

        // Read the ZIP64 archive as input. Replace one entry and append one new file.
        Files.writeString(work.resolve("a"), "updated");
        Files.writeString(work.resolve("c"), "third");
        ZipStorage.archive(archive, workspace, launcher, listener, Map.of("items/a", "a", "items/c", "c"));
        try (ZipFile zip = new ZipFile(archive)) {
            assertEquals(INITIAL_COUNT + 3, zip.size());
            for (int i = 0; i < INITIAL_COUNT; i++) {
                String name = "items/" + i;
                assertContent(zip, name, name);
            }
            assertContent(zip, "items/a", "updated");
            assertContent(zip, "items/b", "second");
            assertContent(zip, "items/c", "third");
        }
        assertEquals(0, tmp.getRoot().list((dir, name) -> name.endsWith(".writing.zip")).length);
    }

    static void seed(File archive) throws IOException {
        // Seed a small ordinary ZIP directly to avoid creating tens of thousands of files.
        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(archive.toPath())))) {
            for (int i = 0; i < INITIAL_COUNT; i++) {
                String name = "items/" + i;
                byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
                CRC32 crc = new CRC32();
                crc.update(bytes);
                ZipEntry entry = new ZipEntry(name);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytes.length);
                entry.setCrc(crc.getValue());
                out.putNextEntry(entry);
                out.write(bytes);
                out.closeEntry();
            }
        }
    }

    private static void assertContent(ZipFile zip, String name, String expected) throws Exception {
        ZipEntry entry = zip.getEntry(name);
        assertNotNull(name, entry);
        try (InputStream in = zip.getInputStream(entry)) {
            assertArrayEquals(name, expected.getBytes(StandardCharsets.UTF_8), in.readAllBytes());
        }
    }
}
