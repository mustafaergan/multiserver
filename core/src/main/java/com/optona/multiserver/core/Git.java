package com.optona.multiserver.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The few git questions and commands the manager needs. */
final class Git {
    /** Branch and commit of a working folder; both null when it is not a git repository. */
    static final class Info {
        final String branch;
        final String commit;
        final long at = System.currentTimeMillis();

        Info(String branch, String commit) {
            this.branch = branch;
            this.commit = commit;
        }
    }

    private Git() {
    }

    static Info info(Path dir) {
        try {
            Exec.Result branch = Exec.run(dir, 15, "git", "rev-parse", "--abbrev-ref", "HEAD");
            if (!branch.ok()) return new Info(null, null);
            Exec.Result commit = Exec.run(dir, 15, "git", "rev-parse", "--short", "HEAD");
            return new Info(branch.out, commit.ok() ? commit.out : null);
        } catch (IOException e) {
            // git is not installed or the folder is gone; the server still runs, only without branch features.
            return new Info(null, null);
        }
    }

    /** Branch names come from callers (an AI agent included), so they are checked before reaching git. */
    static void checkBranchName(String branch) {
        boolean bad = branch.isEmpty() || branch.length() > 200 || branch.startsWith("-") || branch.contains("..");
        for (int k = 0; k < branch.length() && !bad; k++) {
            char c = branch.charAt(k);
            bad = c <= ' ' || c == 0x7f || "~^:?*[\\".indexOf(c) >= 0;
        }
        if (bad) throw new ToolException("Invalid branch name: " + branch);
    }

    /** Folder-safe form of a branch name. */
    static String sanitize(String branch) {
        return branch.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static void addWorktree(Path repo, Path target, String branch) throws IOException {
        if (Files.isDirectory(target.resolve(".git")) || Files.isRegularFile(target.resolve(".git"))) return;
        Files.createDirectories(target.getParent());
        // A folder removed by hand leaves a stale registration behind; prune clears it.
        Exec.run(repo, 30, "git", "worktree", "prune");
        Exec.Result r = Exec.run(repo, 300, "git", "worktree", "add", target.toString(), branch);
        if (!r.ok()) throw new ToolException("git worktree add failed for branch \"" + branch + "\": " + r.out);
    }

    /** Refuses when the worktree has uncommitted changes; that is intended, nothing is forced. */
    static String removeWorktree(Path repo, Path target) throws IOException {
        Exec.Result r = Exec.run(repo, 120, "git", "worktree", "remove", target.toString());
        return r.ok() ? null : r.out;
    }
}
