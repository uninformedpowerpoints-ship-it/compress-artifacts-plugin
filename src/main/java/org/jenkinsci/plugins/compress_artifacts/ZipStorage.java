/*
 * The MIT License
 *
 * Copyright 2014 Jesse Glick.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package org.jenkinsci.plugins.compress_artifacts;

import com.google.common.collect.MapMaker;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.BuildListener;
import hudson.util.io.Archiver;
import hudson.util.io.ArchiverFactory;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import javax.annotation.Nonnull;

import jenkins.util.VirtualFile;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.springframework.web.util.UriUtils;

final class ZipStorage extends VirtualFile {

    // Preserve the serial form of artifact references created before reader coordination.
    private static final long serialVersionUID = 8150461106133014813L;

    // Restored VirtualFiles and fresh manager roots must coordinate on the same ZIP.
    // Weak values let the controller reclaim idle entries once readers and writers finish.
    private static final ConcurrentMap<Path, ArchiveAccess> ACCESS = new MapMaker().weakValues().makeMap();

    private static ArchiveAccess accessFor(File archive) {
        return ACCESS.computeIfAbsent(archive.toPath().toAbsolutePath().normalize(), path -> new ArchiveAccess());
    }

    private ArchiveReader openArchive() throws IOException {
        return accessFor(archive).open(archive);
    }

    // ZipFile reads entry names as UTF-8 even when the agent uses a legacy code page.
    private static final class Utf8ZipFactory extends ArchiverFactory {
        private static final long serialVersionUID = 1L;

        @Override
        public Archiver create(OutputStream out, Charset ignored) throws IOException {
            return ArchiverFactory.ZIP.create(out, StandardCharsets.UTF_8);
        }
    }

    static VirtualFile root(File archive) {
        return new ZipStorage(archive, "");
    }

    // The artifact manager serializes calls for a single build.
    static void archive(File archive, FilePath workspace, Launcher launcher, BuildListener listener, Map<String,String> artifacts) throws IOException, InterruptedException {
        ArchiveAccess access = accessFor(archive);
        Path destination = archive.toPath().toAbsolutePath();
        Path incoming = Files.createTempFile(destination.getParent(), "archive-", ".writing.zip");
        try {
            try (OutputStream out = Files.newOutputStream(incoming)) {
                workspace.archive(new Utf8ZipFactory(), out, new FilePath.ExplicitlySpecifiedDirScanner(artifacts));
            }

            if (Files.notExists(destination)) {
                access.replace(incoming, destination);
                return;
            }

            Path merged = Files.createTempFile(destination.getParent(), "archive-", ".writing.zip");
            try {
                mergeArchives(destination, incoming, merged);
                access.replace(merged, destination);
            } finally {
                Files.deleteIfExists(merged);
            }
        } finally {
            Files.deleteIfExists(incoming);
        }
    }

    private static void mergeArchives(Path previous, Path incoming, Path merged) throws IOException {
        // Keep the compressed data and ZIP entry metadata without decompressing old artifacts.
        try (org.apache.commons.compress.archivers.zip.ZipFile oldZip =
                     org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(previous).get();
             org.apache.commons.compress.archivers.zip.ZipFile newZip =
                     org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(incoming).get();
             ZipArchiveOutputStream output = new ZipArchiveOutputStream(merged)) {
            // Raw copy still re-encodes names. Distinct legacy names can decode to the same string.
            Enumeration<ZipArchiveEntry> entries = oldZip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                if (!Arrays.equals(entry.getRawName(), entry.getName().getBytes(StandardCharsets.UTF_8))) {
                    throw new ZipException("Cannot safely preserve an existing artifact ZIP entry name in UTF-8");
                }
                checkParents(entry.getName(), newZip);
            }
            entries = newZip.getEntries();
            while (entries.hasMoreElements()) {
                checkParents(entries.nextElement().getName(), oldZip);
            }
            oldZip.copyRawEntries(output, entry -> newZip.getEntry(entry.getName()) == null);
            newZip.copyRawEntries(output, entry -> true);
        }
    }

    // child() prefers directories. A file at a directory path would disappear from downloads.
    private static void checkParents(String name, org.apache.commons.compress.archivers.zip.ZipFile other) throws ZipException {
        for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1)) {
            String parent = name.substring(0, slash);
            if (other.getEntry(parent) != null) {
                throw new ZipException("Cannot archive '" + parent + "' as both a file and a directory");
            }
        }
    }

    static boolean delete(File archive) throws IOException, InterruptedException {
        return archive.delete();
    }

    // Windows cannot atomically replace a ZIP while a reader still holds it open.
    // Wait only for publication, so compression and merging can run alongside downloads.
    private static final class ArchiveAccess {
        private int readers;

        synchronized ArchiveReader open(File archive) throws IOException {
            ZipFile zip = new ZipFile(archive);
            readers++;
            return new ArchiveReader(zip, this);
        }

        synchronized void readerClosed() {
            if (--readers == 0) {
                notifyAll();
            }
        }

        synchronized void replace(Path staged, Path destination) throws IOException, InterruptedException {
            while (readers != 0) {
                wait();
            }
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static final class ArchiveReader implements AutoCloseable {
        private final ZipFile zip;
        private final ArchiveAccess access;
        private boolean closed;

        ArchiveReader(ZipFile zip, ArchiveAccess access) {
            this.zip = zip;
            this.access = access;
        }

        @Override public synchronized void close() throws IOException {
            if (!closed) {
                closed = true;
                try {
                    zip.close();
                } finally {
                    access.readerClosed();
                }
            }
        }
    }

    private final File archive;
    private final String path;

    private ZipStorage(File archive, String path) {
        this.archive = archive;
        this.path = path;
    }
    
    @Override public String getName() {
        return path.replaceFirst("^(.+/)?([^/]+)/?$", "$2");
    }
    
    @Override public URI toURI() {
        try {
            // If no scheme is provided, beginning of the path is parsed as the scheme causing validation problems.
            // Using some scheme to workaround that + prepending prefix to avoid empty URI path.
            return new URI("zip", "./" + UriUtils.encodePath(path, StandardCharsets.UTF_8), null);
        } catch (URISyntaxException x) {
            throw new AssertionError(x);
        }
    }

    @Override public VirtualFile getParent() {
        int length = path.length();
        if (length == 0) return null; // Root has no parent

        int last = path.lastIndexOf('/');
        if (last < 0) return root(archive); // Top level file

        if (last + 1 != length) {
            return new ZipStorage(archive, path.substring(0, last + 1));
        }

        // trailing '/' found
        last = path.lastIndexOf('/', last - 1);
        if (last == -1) return root(archive); // Top level dir

        return new ZipStorage(archive, path.substring(0, last + 1));
    }

    private boolean looksLikeDir() {
        return path.length() == 0 || path.endsWith("/");
    }
    
    @Override public boolean isDirectory() throws IOException {
        if (!looksLikeDir() || !archive.exists()) {
            return false;
        }
        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String p = entry.getName();
                if (p.startsWith(path)) {
                    return true;
                }
            }
            return false;
        }
    }
    
    @Override public boolean isFile() throws IOException {
        if (looksLikeDir() || !archive.exists()) {
            return false;
        }
        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            return zf.getEntry(path) != null;
        }
    }
    
    @Override public boolean exists() throws IOException {
        if (!archive.exists()) return false;

        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String p = entry.getName();
                if (looksLikeDir() ? p.startsWith(path) : p.equals(path)) {
                    return true;
                }
            }
            return false;
        }
    }
    
    @Override public VirtualFile[] list() throws IOException {
        if (!looksLikeDir() || !archive.exists()) {
            return new VirtualFile[0];
        }
        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            Set<VirtualFile> files = new HashSet<VirtualFile>();
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String p = entry.getName();
                if (p.startsWith(path)) {
                    String pth = path + p.substring(path.length()).replaceFirst("/.+", "/");
                    files.add(new ZipStorage(archive, pth));
                }
            }
            return files.toArray(new VirtualFile[files.size()]);
        }
    }
    
    @Override public VirtualFile child(String name) {
        // TODO this is ugly; would be better to not require / on path
        ZipStorage f = new ZipStorage(archive, path + name + '/');
        try {
            if (f.isDirectory()) {
                return f;
            }
        } catch (IOException x) {
        }
        return new ZipStorage(archive, path + name);
    }
    
    @Override public long length() throws IOException {
        if (!archive.exists()) return 0;

        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            ZipEntry entry = zf.getEntry(path);
            return entry != null ? entry.getSize() : 0;
        }
    }
    
    @Override public long lastModified() throws IOException {
        if (!archive.exists()) return 0;

        try (ArchiveReader reader = openArchive()) {
            ZipFile zf = reader.zip;
            ZipEntry entry = zf.getEntry(path);
            return entry != null ? entry.getTime() : 0;
        }
    }
    
    @Override public boolean canRead() throws IOException {
        return true;
    }

    @Override public InputStream open() throws IOException {
        if (!archive.exists()) throw new FileNotFoundException(path + " (No such file or directory)");

        if (looksLikeDir()) {
            // That is what java.io.FileInputStream.open throws
            throw new FileNotFoundException(this + " (Is a directory)");
        }
        ArchiveReader reader = openArchive();
        try {
            ZipEntry entry = reader.zip.getEntry(path);
            if (entry == null) {
                throw new FileNotFoundException(path + " (No such file or directory)");
            }
            return new EntryInputStream(reader, entry);
        } catch (IOException | RuntimeException | Error x) {
            try {
                reader.close();
            } catch (IOException cleanup) {
                x.addSuppressed(cleanup);
            }
            throw x;
        }
    }

    private static final class EntryInputStream extends FilterInputStream {

        private static final Logger LOGGER = Logger.getLogger(EntryInputStream.class.getName());

        private final @Nonnull ArchiveReader reader;
        private Exception acquired = new Exception("Opened by:");

        private EntryInputStream(ArchiveReader reader, ZipEntry entry) throws IOException {
            super(reader.zip.getInputStream(entry));
            this.reader = reader;
        }

        @Override
        public synchronized void close() throws IOException {
            if (acquired != null) {
                try {
                    super.close();
                } finally {
                    acquired = null;
                    reader.close();
                }
            }
        }

        @Override
        protected void finalize() throws Throwable {
            synchronized (this) {
                if (acquired != null) {
                    try {
                        LOGGER.log(Level.WARNING, "InputStream created by ZipStorage#open() not closed properly", acquired);
                        close();
                    } catch (Throwable ex) {
                        LOGGER.log(Level.WARNING, "Failed to finalize", ex);
                    }
                }
            }
        }
    }
}
