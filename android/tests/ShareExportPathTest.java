package com.skyofyao.huiji;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Pure filesystem checks for private export bounds; no receiver or cloud account is used. */
public final class ShareExportPathTest {
    private static final String NAME = "huiji-20261017-120000-550e8400-e29b-41d4-a716-446655440000.zip";
    private static int checks;
    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt, String label) throws Exception {
        checks++;
        try { attempt.run(); } catch (java.io.IOException expected) { return; }
        throw new AssertionError(label);
    }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    public static void main(String[] args) throws Exception {
        File workspace = Files.createTempDirectory("huiji-share-test-").toFile();
        try {
            File root = ShareExportProvider.exportDirectory(workspace);
            if (!root.mkdirs()) throw new AssertionError("create test export directory");
            File expected = new File(root, NAME);
            check(ShareExportProvider.resolveExport(workspace, NAME, false).equals(expected.getCanonicalFile()), "valid generated destination");
            reject(() -> ShareExportProvider.resolveExport(workspace, "../" + NAME, false), "relative traversal");
            reject(() -> ShareExportProvider.resolveExport(workspace, "..\\" + NAME, false), "Windows traversal");
            reject(() -> ShareExportProvider.resolveExport(workspace, "/" + NAME, false), "absolute path");
            reject(() -> ShareExportProvider.resolveExport(workspace, "%2e%2e%2f" + NAME, false), "encoded traversal");
            reject(() -> ShareExportProvider.resolveExport(workspace, NAME + ".txt", false), "non-ZIP extension");
            reject(() -> ShareExportProvider.resolveExport(workspace, "." + NAME + ".pending", false), "incomplete archive is private");
            reject(() -> ShareExportProvider.resolveExport(workspace, "meeting.zip", false), "unrestricted names rejected");
            reject(() -> ShareExportProvider.resolveExport(workspace, NAME, true), "missing archive");
            if (!expected.mkdir()) throw new AssertionError("make directory fixture");
            reject(() -> ShareExportProvider.resolveExport(workspace, NAME, true), "directory cannot be shared");
            if (!expected.delete()) throw new AssertionError("remove directory fixture");
            try (FileOutputStream out = new FileOutputStream(expected)) { out.write(new byte[40]); }
            reject(() -> ShareExportProvider.resolveExport(workspace, NAME, true), "renaming private bytes as ZIP is rejected");
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(expected))) {
                zip.putNextEntry(new ZipEntry("manifest.json")); zip.write("{}".getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            }
            check(ShareExportProvider.resolveExport(workspace, NAME, true).equals(expected.getCanonicalFile()), "completed archive is readable");
            File outside = new File(workspace, "outside.zip"); Files.copy(expected.toPath(), outside.toPath());
            if (!expected.delete()) throw new AssertionError("remove valid archive fixture");
            try {
                Files.createSymbolicLink(expected.toPath(), outside.toPath());
                reject(() -> ShareExportProvider.resolveExport(workspace, NAME, true), "symlink export target rejected");
                Files.delete(expected.toPath());
                Files.delete(root.toPath());
                File externalDirectory = new File(workspace, "outside-directory");
                if (!externalDirectory.mkdir()) throw new AssertionError("create outside directory");
                Files.createSymbolicLink(root.toPath(), externalDirectory.toPath());
                reject(() -> ShareExportProvider.exportDirectory(workspace), "symlink export root rejected");
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException noSymlinkSupport) {
                System.out.println("Symlink fixture unavailable on this host; canonical path checks remain enabled");
            }
            System.out.println("ShareExportPath: " + checks + " filename, traversal, archive, and canonical containment checks passed");
        } finally {
            String permitted = new File(System.getProperty("java.io.tmpdir")).getCanonicalPath() + File.separator + "huiji-share-test-";
            if (!workspace.getCanonicalPath().startsWith(permitted)) throw new AssertionError("Refuse cleanup outside the generated test directory");
            try (java.util.stream.Stream<Path> paths = Files.walk(workspace.toPath())) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (Exception ignored) { } });
            }
        }
    }
}
