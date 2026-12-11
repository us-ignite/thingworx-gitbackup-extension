package org.us_ignite.thingworx.jgit.extension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

/**
 * The merge mode of Sync to ThingWorx: a three-way decision, per entity, between the Git file in
 * the working tree, what ThingWorx holds, and the state at the last sync.
 *
 * <p>The state is a commit under {@value #REF}, never on a branch and never pushed. Its tree holds:
 *
 * <ul>
 *   <li>{@code base/<path>}: each file as ThingWorx was last reconciled with it, the common
 *       ancestor of both sides;
 *   <li>{@code server/<path>}: for an entity known to differ from its base, what ThingWorx held
 *       when it was last exported, when that is known;
 *   <li>{@value #DIVERGED_FILE}: the keys ({@code <collection>/<name>}) of the entities that differ
 *       from their base in ThingWorx, one per line.
 * </ul>
 *
 * <p>Git changed an entity when its working-tree file differs from its base. ThingWorx changed it
 * when its modified date is after the last sync, or it is listed as diverged. The modified date
 * alone is not enough: an entity kept at one sync is no longer newer than the sync after it.
 */
final class SyncMerge {
    static final String REF = "refs/thingworx/sync";

    private static final String BASE = "base/";
    private static final String SERVER = "server/";
    static final String DIVERGED_FILE = "diverged";

    static final String CONFLICT_REASON =
            "Changed in both Git and ThingWorx since the last sync, so the ThingWorx copy was"
                    + " kept. Run Sync from ThingWorx, merge the two in Git, and sync again.";

    /** What merge mode does with one entity. */
    enum Action {
        /** Only Git changed it: import the Git file. */
        IMPORT,
        /** Only ThingWorx changed it: keep the ThingWorx copy. */
        KEEP,
        /** Both changed it: keep the ThingWorx copy and report it. */
        CONFLICT,
        /** Neither changed it, or both hold the same content: nothing to do. */
        SKIP
    }

    static Action decide(boolean gitChanged, boolean thingworxChanged) {
        if (gitChanged) return thingworxChanged ? Action.CONFLICT : Action.IMPORT;
        return thingworxChanged ? Action.KEEP : Action.SKIP;
    }

    /** The key of an entity: {@code <collection>/<name>}. */
    static String key(String collection, String name) {
        return collection + "/" + name;
    }

    /**
     * Writes {@code content} to the repository as a blob and returns its id. The recorded state
     * refers to these blobs, so they must exist for garbage collection to keep the state.
     */
    static ObjectId insertBlob(ObjectInserter inserter, byte[] content) throws IOException {
        return inserter.insert(Constants.OBJ_BLOB, content);
    }

    // ---------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------

    /** The state at the last sync; see the class description. */
    static final class State {
        final Map<String, ObjectId> base;
        final Map<String, ObjectId> server;
        final Set<String> diverged;
        /** Whether a state was recorded; merge mode needs one. */
        final boolean recorded;

        State(
                Map<String, ObjectId> base,
                Map<String, ObjectId> server,
                Set<String> diverged,
                boolean recorded) {
            this.base = new TreeMap<>(base);
            this.server = new TreeMap<>(server);
            this.diverged = new TreeSet<>(diverged);
            this.recorded = recorded;
        }

        static State empty() {
            return new State(Map.of(), Map.of(), Set.of(), false);
        }

        /** Reads the recorded state, or an empty one when none was recorded. */
        static State read(Repository repository) throws IOException {
            Ref ref = repository.exactRef(REF);
            if (ref == null) return empty();
            Map<String, ObjectId> base = new TreeMap<>();
            Map<String, ObjectId> server = new TreeMap<>();
            Set<String> diverged = new TreeSet<>();
            try (RevWalk walk = new RevWalk(repository);
                    TreeWalk tree = new TreeWalk(repository)) {
                RevCommit commit = walk.parseCommit(ref.getObjectId());
                tree.addTree(commit.getTree());
                tree.setRecursive(true);
                while (tree.next()) {
                    String path = tree.getPathString();
                    ObjectId id = tree.getObjectId(0);
                    if (path.startsWith(BASE)) {
                        base.put(path.substring(BASE.length()), id);
                    } else if (path.startsWith(SERVER)) {
                        server.put(path.substring(SERVER.length()), id);
                    } else if (path.equals(DIVERGED_FILE)) {
                        String lines =
                                new String(
                                        repository.open(id).getBytes(), StandardCharsets.UTF_8);
                        for (String line : lines.split("\n")) {
                            if (!line.isBlank()) diverged.add(line.strip());
                        }
                    }
                }
            }
            return new State(base, server, diverged, true);
        }

        /** Records this state as a new commit under {@value #REF}. */
        void write(Repository repository, ObjectInserter inserter) throws IOException {
            DirCache index = DirCache.newInCore();
            DirCacheBuilder builder = index.builder();
            base.forEach((path, id) -> builder.add(entry(BASE + path, id)));
            server.forEach((path, id) -> builder.add(entry(SERVER + path, id)));
            if (!diverged.isEmpty()) {
                byte[] lines =
                        (String.join("\n", diverged) + "\n").getBytes(StandardCharsets.UTF_8);
                builder.add(
                        entry(DIVERGED_FILE, inserter.insert(Constants.OBJ_BLOB, lines)));
            }
            builder.finish();
            ObjectId tree = index.writeTree(inserter);
            PersonIdent who = new PersonIdent("ThingWorx sync", "thingworx-sync@localhost");
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(tree);
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage("The state of the last sync with ThingWorx\n");
            ObjectId id = inserter.insert(commit);
            inserter.flush();
            RefUpdate update = repository.updateRef(REF);
            update.setNewObjectId(id);
            update.setForceUpdate(true);
            RefUpdate.Result result = update.update();
            switch (result) {
                case NEW, FORCED, FAST_FORWARD, NO_CHANGE -> {}
                default -> throw new IOException("Could not record the sync state: " + result);
            }
        }

        private static DirCacheEntry entry(String path, ObjectId id) {
            DirCacheEntry entry = new DirCacheEntry(path);
            entry.setFileMode(FileMode.REGULAR_FILE);
            entry.setObjectId(id);
            return entry;
        }

        /**
         * Updates the state after a complete Sync from ThingWorx. {@code exported} maps each file
         * in the tracked project folders, as the export left them, to its key and content; {@code
         * committed} gives the blob each path has in {@code HEAD}, used as the base of a path that
         * has none yet. A file that matches its base marks the entity as in step; one that differs
         * marks it as diverged and remembers what ThingWorx held.
         */
        State afterExport(Map<String, Exported> exported, Map<String, ObjectId> committed) {
            Map<String, ObjectId> nextBase = new TreeMap<>(base);
            Map<String, ObjectId> nextServer = new TreeMap<>();
            Set<String> nextDiverged = new TreeSet<>();
            for (var item : exported.entrySet()) {
                String path = item.getKey();
                Exported file = item.getValue();
                ObjectId from = nextBase.get(path);
                if (from == null) {
                    from = committed.get(path);
                    if (from != null) nextBase.put(path, from);
                }
                if (!file.blob().equals(from)) {
                    nextDiverged.add(file.key());
                    nextServer.put(path, file.blob());
                }
            }
            return new State(nextBase, nextServer, nextDiverged, true);
        }
    }

    /** A file in the working tree right after an export: its entity key and blob id. */
    record Exported(String key, ObjectId blob) {}

    // ---------------------------------------------------------------------------------------
    // One Sync to ThingWorx
    // ---------------------------------------------------------------------------------------

    /** One decision: a file, its entity, project, working-tree blob and what is done with it. */
    private record Decided(
            String path, String key, String project, ObjectId blob, Action action, boolean same) {}

    private final ObjectInserter inserter;
    private final State state;
    private final boolean force;
    private final Set<String> modified;
    private final Map<String, Decided> decided = new LinkedHashMap<>();

    /**
     * @param inserter writes the decided files as blobs; flushed by {@link State#write}
     * @param state the state at the last sync
     * @param force import every Git file, as Sync to ThingWorx does without merge mode
     * @param modified the keys of the entities whose modified date is after the last sync, and of
     *     the Data Tables whose rows changed
     */
    SyncMerge(ObjectInserter inserter, State state, boolean force, Set<String> modified) {
        this.inserter = inserter;
        this.state = state;
        this.force = force;
        this.modified = Set.copyOf(modified);
    }

    boolean force() {
        return force;
    }

    /** Whether ThingWorx changed the entity since it was last reconciled with Git. */
    boolean thingworxChanged(String key) {
        return modified.contains(key) || state.diverged.contains(key);
    }

    /**
     * Decides what to do with one Git file and remembers it for {@link #finish}.
     *
     * @param path the repository-relative path of the file
     * @param key the entity key, see {@link #key}
     * @param project the tracked project the file belongs to
     * @param content the file as it would be imported
     */
    Action decide(String path, String key, String project, byte[] content) throws IOException {
        ObjectId blob = insertBlob(inserter, content);
        Action action;
        boolean same = false;
        if (force) {
            action = Action.IMPORT;
        } else {
            boolean gitChanged = !blob.equals(state.base.get(path));
            boolean thingworxChanged = thingworxChanged(key);
            // ThingWorx already holds exactly this file: it was exported, then committed as is.
            if (thingworxChanged
                    && !modified.contains(key)
                    && blob.equals(state.server.get(path))) {
                same = true;
                action = Action.SKIP;
            } else {
                action = decide(gitChanged, thingworxChanged);
            }
        }
        decided.put(path, new Decided(path, key, project, blob, action, same));
        return action;
    }

    /** The keys decided with {@code action}, in the order they were decided. */
    List<String> keys(Action action) {
        List<String> keys = new ArrayList<>();
        for (Decided item : decided.values()) {
            if (item.action() == action && !keys.contains(item.key())) keys.add(item.key());
        }
        return keys;
    }

    /**
     * The state after the import: an imported file becomes the base of its entity, which is in
     * step again; a kept or conflicting entity stays diverged; an entity whose import failed keeps
     * its old base, so the next sync tries it again. A ThingWorx change to an entity Git has no
     * file for is remembered as diverged too.
     *
     * @param failures what could not be imported; a failure with a blank collection is a whole
     *     project, one with a blank entity a whole collection
     */
    State finish(List<SyncFailures.Failure> failures) {
        Map<String, ObjectId> nextBase = new TreeMap<>(state.base);
        Map<String, ObjectId> nextServer = new TreeMap<>(state.server);
        Set<String> nextDiverged = new TreeSet<>(state.diverged);
        Set<String> seen = new java.util.HashSet<>();
        for (Decided item : decided.values()) {
            seen.add(item.key());
            switch (item.action()) {
                case IMPORT -> {
                    if (failed(item, failures)) {
                        if (thingworxChanged(item.key())) nextDiverged.add(item.key());
                    } else {
                        nextBase.put(item.path(), item.blob());
                        nextServer.remove(item.path());
                        nextDiverged.remove(item.key());
                    }
                }
                case KEEP, CONFLICT -> {
                    nextDiverged.add(item.key());
                    // Changed again since it was exported, so its content is no longer known.
                    if (modified.contains(item.key())) nextServer.remove(item.path());
                }
                case SKIP -> {
                    if (item.same()) {
                        nextBase.put(item.path(), item.blob());
                        nextServer.remove(item.path());
                        nextDiverged.remove(item.key());
                    }
                }
            }
        }
        for (String key : modified) {
            if (!seen.contains(key)) nextDiverged.add(key);
        }
        return new State(nextBase, nextServer, nextDiverged, true);
    }

    private static boolean failed(Decided item, List<SyncFailures.Failure> failures) {
        int slash = item.key().indexOf('/');
        String collection = item.key().substring(0, slash);
        String name = item.key().substring(slash + 1);
        for (SyncFailures.Failure failure : failures) {
            if (!failure.project().isEmpty() && !failure.project().equals(item.project())) continue;
            if (failure.collection().isEmpty()) return true;
            if (!failure.collection().equals(collection)) continue;
            if (failure.entity().isEmpty() || failure.entity().equals(name)) return true;
        }
        return false;
    }
}
