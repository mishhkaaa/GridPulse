package com.gridpulse.testsupport;

import java.nio.file.Files;
import java.nio.file.Path;

/** Locates the repository root (the directory that contains docs/contracts) from any module's working directory. */
public final class RepoPaths {
    private RepoPaths() {}

    public static Path root() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            if (Files.isDirectory(p.resolve("docs/contracts/events"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("repo root (docs/contracts/events) not found above " + System.getProperty("user.dir"));
    }

    public static Path eventSchemas() { return root().resolve("docs/contracts/events/schemas"); }
    public static Path eventExamples() { return root().resolve("docs/contracts/events/examples"); }
}
