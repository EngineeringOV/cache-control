package cachecontrol;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deletes in two steps: {@link #plan} works out what would happen to each entry (and what is blocked), the window
 * shows that as a preview, and {@link #execute} carries it out.
 */
final class Deleter {
    private Deleter() {}

    enum Action {
        /** Move the file or folder to the recycle bin (or delete it). */
        DELETE,
        /** Shared with other programs: only detach this program, keep the file. */
        UNLINK,
        /** Already missing from disk: only drop the entry. */
        FORGET
    }

    static final class Item {
        final Entry entry;
        final Action action;
        /** Why it won't be deleted, or null. */
        final String blocked;
        /** Size or modification time differ from the index. */
        final boolean changed;
        /** Other programs that use the file. */
        final List<String> others;
        final String program;

        Item(Entry entry, Action action, String blocked, boolean changed, List<String> others, String program) {
            this.entry = entry;
            this.action = action;
            this.blocked = blocked;
            this.changed = changed;
            this.others = others;
            this.program = program;
        }
    }

    record Result(int deleted, int unlinked, int forgotten, int skipped, long bytes, List<String> errors) {}

    static boolean trashSupported() {
        return !GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()
                && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH);
    }

    /**
     * @param program null to delete the entries outright; a name to delete them "for that program", which only
     *                detaches the program from entries other programs still use
     */
    static List<Item> plan(Collection<Entry> entries, String program, Index index) {
        Map<Path, Set<String>> trackedByRepo = new HashMap<>();
        List<String> protectedRoots = new ArrayList<>();
        for (Index.Program p : index.programs()) if (p.root != null) protectedRoots.add(p.root);
        protectedRoots.add(PathUtil.norm(Path.of(System.getProperty("user.home"))));

        List<Item> items = new ArrayList<>();
        for (Entry e : entries) {
            List<String> others = new ArrayList<>(e.programs);
            if (program != null) others.removeIf(program::equalsIgnoreCase);
            if (program != null && !others.isEmpty()) {
                items.add(new Item(e, Action.UNLINK, null, false, others, program));
                continue;
            }
            Path p = Path.of(e.path);
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                items.add(new Item(e, Action.FORGET, null, false, others, program));
                continue;
            }
            String blocked = blockReason(e, p, protectedRoots, trackedByRepo, index);
            long[] sm = PathUtil.sizeAndMtime(p);
            boolean changed = (e.size >= 0 && sm[0] != e.size) || sm[1] != e.lastWrite; // size -1: not measured yet
            items.add(new Item(e, Action.DELETE, blocked, changed, others, program));
        }
        return items;
    }

    private static String blockReason(Entry e, Path p, List<String> protectedRoots, Map<Path, Set<String>> trackedByRepo,
                                      Index index) {
        String n = PathUtil.norm(p);
        if (PathUtil.insideGitDir(n)) return "inside a .git folder";
        if (p.getParent() == null) return "drive root";
        if (PathUtil.isUnder(n, PathUtil.norm(index.home))) return "CacheControl's own data";
        for (String root : protectedRoots)
            if (PathUtil.isUnder(root, n)) return "contains a program folder or the home folder";
        boolean dir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        if (dir && containsGitDir(p)) return "contains a git repo";
        Path repo = Git.repoRoot(dir ? p : p.getParent());
        if (repo != null) {
            Set<String> tracked = trackedByRepo.computeIfAbsent(repo, r -> {
                try {
                    return Git.trackedKeys(r);
                } catch (IOException ex) {
                    return null;
                }
            });
            if (tracked == null) return "git can't list the repo's files, so it can't be checked";
            String key = PathUtil.key(n);
            if (tracked.contains(key)) return "tracked by git";
            if (dir) for (String t : tracked) if (t.startsWith(key + "/")) return "contains files tracked by git";
        }
        return null;
    }

    private static boolean containsGitDir(Path dir) {
        boolean[] found = {false};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    if (d.getFileName() != null && d.getFileName().toString().equalsIgnoreCase(".git")) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (f.getFileName().toString().equalsIgnoreCase(".git")) { // worktree/submodule .git file
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException ex) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            return true; // can't tell: treat as unsafe
        }
        return found[0];
    }

    static Result execute(List<Item> items, boolean includeChanged, boolean permanent, Index index) {
        int deleted = 0, unlinked = 0, forgotten = 0, skipped = 0;
        long bytes = 0;
        List<String> errors = new ArrayList<>();
        boolean trash = !permanent && trashSupported();
        for (Item it : items) {
            String key = it.entry.key();
            switch (it.action) {
                case UNLINK -> {
                    index.removeProgram(key, it.program);
                    unlinked++;
                }
                case FORGET -> {
                    index.remove(List.of(key));
                    forgotten++;
                }
                case DELETE -> {
                    if (it.blocked != null || (it.changed && !includeChanged)) {
                        skipped++;
                        continue;
                    }
                    if (!permanent && !trash) {
                        errors.add(it.entry.path + ": recycle bin not available");
                        skipped++;
                        continue;
                    }
                    try {
                        Path p = Path.of(it.entry.path);
                        if (trash) {
                            if (!Desktop.getDesktop().moveToTrash(p.toFile()))
                                throw new IOException("could not move to the recycle bin");
                        } else PathUtil.deleteRecursively(p);
                        index.remove(List.of(key));
                        if (it.entry.dir) index.markGoneBelow(key);
                        bytes += Math.max(0, it.entry.size);
                        deleted++;
                    } catch (IOException | RuntimeException ex) {
                        errors.add(it.entry.path + ": " + ex.getMessage());
                    }
                }
            }
        }
        try {
            index.sync();
        } catch (IOException ex) {
            errors.add("saving the index: " + ex.getMessage());
        }
        return new Result(deleted, unlinked, forgotten, skipped, bytes, errors);
    }
}
