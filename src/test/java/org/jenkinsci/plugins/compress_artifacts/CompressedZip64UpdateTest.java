// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.BuildListener;
import hudson.model.StreamBuildListener;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import jenkins.util.VirtualFile;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class CompressedZip64UpdateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long LIMIT = 1L << 32;
    private static final String BIG = "large.bin";
    private static final String LATE = "later.txt";
    private static final byte[] TRAILER = "added after the boundary".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SMALL = "replacement".getBytes(StandardCharsets.UTF_8);

    private static byte[] hash(InputStream in, long size) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream stream = new DigestInputStream(in, digest)) {
            assertEquals(size, stream.transferTo(OutputStream.nullOutputStream()));
        }
        return digest.digest();
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format("%02x", b));
        return text.toString();
    }

    private static void assertContents(VirtualFile root, String name, byte[] expected) throws Exception {
        try (InputStream stream = root.child(name).open()) {
            assertArrayEquals(name, expected, stream.readAllBytes());
        }
    }

    @Test public void appendAndShrinkAcrossCompressedZip64Boundary() throws Exception {
        assumeTrue("Opt in to multi-GiB I/O", "OK".equals(System.getenv("CRAZY_BIG")));
        assertTrue("Need 20 GiB of temporary disk space", tmp.getRoot().getUsableSpace() > 5 * LIMIT);
        Path work = tmp.newFolder("workspace").toPath();
        File archive = new File(tmp.getRoot(), "archive.zip");
        FilePath workspace = new FilePath(work.toFile());
        BuildListener listener = new StreamBuildListener(System.out, StandardCharsets.UTF_8);
        Launcher launcher = new Launcher.LocalLauncher(listener);
        Path source = work.resolve(BIG);
        Random random = new Random(47748L);
        byte[] buffer = new byte[1024 * 1024];
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = Files.newOutputStream(source)) {
            for (int i = 0; i < 4097; i++) {
                random.nextBytes(buffer);
                digest.update(buffer);
                out.write(buffer);
            }
        }
        long size = Files.size(source);
        assertEquals(LIMIT + buffer.length, size);
        byte[] expected = digest.digest();
        System.out.println("Source bytes=" + size + " SHA-256=" + hex(expected));
        ZipStorage.archive(archive, workspace, launcher, listener, Map.of(BIG, BIG));
        long compressed, crc, timestamp;
        byte[] raw;
        try (ZipFile zip = ZipFile.builder().setPath(archive.toPath()).get()) {
            ZipArchiveEntry entry = zip.getEntry(BIG);
            assertNotNull(entry);
            assertEquals(ZipEntry.DEFLATED, entry.getMethod());
            assertEquals(size, entry.getSize());
            compressed = entry.getCompressedSize();
            assertTrue("Compressed data must exceed 4 GiB", compressed > LIMIT);
            timestamp = entry.getTime();
            crc = entry.getCrc();
            System.out.println("Initial ZIP bytes=" + archive.length() + " DEFLATE bytes=" + compressed + " CRC=" + crc);
            raw = hash(zip.getRawInputStream(entry), compressed);
            System.out.println("Raw SHA-256=" + hex(raw));
        }
        Files.write(source, SMALL);
        Files.write(work.resolve(LATE), TRAILER);
        ZipStorage.archive(archive, workspace, launcher, listener, Map.of(LATE, LATE));
        try (ZipFile zip = ZipFile.builder().setPath(archive.toPath()).get()) {
            ZipArchiveEntry original = zip.getEntry(BIG);
            ZipArchiveEntry late = zip.getEntry(LATE);
            assertNotNull(original);
            assertNotNull(late);
            System.out.println("Merged ZIP bytes=" + archive.length() + " later.txt header offset=" + late.getLocalHeaderOffset());
            assertTrue(late.getLocalHeaderOffset() > LIMIT);
            assertEquals(size, original.getSize());
            assertEquals(compressed, original.getCompressedSize());
            assertEquals(timestamp, original.getTime());
            assertEquals(crc, original.getCrc());
            assertArrayEquals(raw, hash(zip.getRawInputStream(original), compressed));
        }
        VirtualFile root = ZipStorage.root(archive);
        assertEquals(2, root.list().length);
        assertEquals(size, root.child(BIG).length());
        assertArrayEquals(expected, hash(root.child(BIG).open(), size));
        assertContents(root, LATE, TRAILER);
        System.out.println("Verified original size, CRC, timestamp, raw SHA-256, extracted SHA-256 and added bytes");
        ZipStorage.archive(archive, workspace, launcher, listener, Map.of(BIG, BIG));
        try (ZipFile zip = ZipFile.builder().setPath(archive.toPath()).get()) {
            ZipArchiveEntry late = zip.getEntry(LATE);
            assertNotNull(late);
            System.out.println("Shrunk ZIP bytes=" + archive.length() + " later.txt header offset=" + late.getLocalHeaderOffset());
            assertTrue(archive.length() < 1024);
            assertEquals(0L, late.getLocalHeaderOffset());
            assertEquals(SMALL.length, zip.getEntry(BIG).getSize());
        }
        assertEquals(2, root.list().length);
        assertContents(root, LATE, TRAILER);
        assertContents(root, BIG, SMALL);
        assertEquals(0, tmp.getRoot().list((dir, name) -> name.endsWith(".writing.zip")).length);
        System.out.println("Verified both small artifacts after replacement and no leftover staging ZIPs");
    }
}
