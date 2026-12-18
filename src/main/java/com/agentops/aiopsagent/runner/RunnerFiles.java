package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.zip.ZipInputStream;

public final class RunnerFiles {
    private RunnerFiles() {}
    public static Path attempt(Path root, JobManifest job) throws IOException {
        Files.createDirectories(root);
        Path target = location(root,job.taskId(),job.attemptId());
        Files.createDirectories(target);
        return location(root,job.taskId(),job.attemptId());
    }
    static Path location(Path root,String task,String attempt) throws IOException {
        if (!UUID.fromString(task).toString().equals(task) || !UUID.fromString(attempt).toString().equals(attempt))
            throw new PreparationFailure("PATH_REJECTED");
        Path base = root.toRealPath();
        Path target = base.resolve(task).resolve(attempt);
        for (Path part : java.util.List.of(target.getParent(),target)) {
            if (Files.exists(part,LinkOption.NOFOLLOW_LINKS) && (!Files.isDirectory(part,LinkOption.NOFOLLOW_LINKS)
                    || !part.toRealPath().equals(part))) throw new PreparationFailure("PATH_REJECTED");
        }
        return target;
    }
    static void removeAttempt(Path root,String task,String attempt) throws IOException {
        if (!Files.exists(root)) return;
        Path target=location(root,task,attempt);
        if (!Files.exists(target)) return;
        // Walk just this registered attempt. Never follow a link into another task or checkout.
        Files.walkFileTree(target,new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir,java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                if (!dir.toRealPath().equals(dir)) throw new IOException("Unexpected directory link");
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path dir,IOException failure) throws IOException {
                if (failure!=null) throw failure;
                Files.delete(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }
    public static Path regular(Path root, String relative) throws IOException {
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root.normalize()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().startsWith(root.toRealPath())) throw new PreparationFailure("ARTIFACT_REJECTED");
        return file;
    }
    public static void unzip(Path archive, Path destination) throws IOException {
        Files.createDirectories(destination);
        long total = 0;
        int count = 0;
        try (var zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++count > 20_000 || entry.getName().contains("\\") || entry.getName().contains(":")) throw new PreparationFailure("SOURCE_ARCHIVE_REJECTED");
                Path target = destination.resolve(entry.getName()).normalize();
                if (!target.startsWith(destination) || target.equals(destination)) throw new PreparationFailure("SOURCE_ARCHIVE_REJECTED");
                if (entry.isDirectory()) { Files.createDirectories(target); continue; }
                Files.createDirectories(target.getParent());
                try (var output = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = zip.read(buffer)) >= 0;) {
                        if ((total += n) > 100_000_000) throw new PreparationFailure("SOURCE_ARCHIVE_TOO_LARGE");
                        output.write(buffer, 0, n);
                    }
                }
            }
        }
    }
    public static void json(Path file, Object data) throws IOException {
        String content = JsonSupport.canonical(JsonSupport.tree(data));
        Path pending = Files.createTempFile(file.getParent(),".archive-", ".tmp");
        try {
            Files.writeString(pending, content);
            Files.move(pending, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(pending); }
        if (!content.equals(Files.readString(file))) throw new PreparationFailure("ARCHIVE_VERIFY_FAILED");
    }
}
