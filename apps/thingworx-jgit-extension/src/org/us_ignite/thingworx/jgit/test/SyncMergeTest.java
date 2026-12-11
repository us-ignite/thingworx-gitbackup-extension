package org.us_ignite.thingworx.jgit.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The merge mode of Sync to ThingWorx: the per-entity decision and the state recorded between
 * syncs. Uses a real repository and no ThingWorx.
 */
class SyncMergeTest {

    private static final String A = "IOT/Things/A.xml";
    private static final String B = "IOT/Things/B.xml";
    private static final String KEY_A = "Things/A";
    private static final String KEY_B = "Things/B";

    @TempDir Path folder;
    private Git git;
    private Repository repository;
    private ObjectInserter inserter;

    @BeforeEach
    void open() throws Exception {
        git = Git.init().setDirectory(folder.toFile()).call();
        repository = git.getRepository();
        inserter = repository.newObjectInserter();
    }

    @AfterEach
    void close() {
        inserter.close();
        git.close();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private ObjectId blob(String text) throws Exception {
        return SyncMerge.insertBlob(inserter, bytes(text));
    }

    /** A recorded state where A and B were last synced as "a0" and "b0". */
    private SyncMerge.State synced() throws Exception {
        return new SyncMerge.State(
                Map.of(A, blob("a0"), B, blob("b0")), Map.of(), Set.of(), true);
    }

    @Test
    void decideIsAThreeWayMerge() {
        assertEquals(SyncMerge.Action.IMPORT, SyncMerge.decide(true, false));
        assertEquals(SyncMerge.Action.KEEP, SyncMerge.decide(false, true));
        assertEquals(SyncMerge.Action.CONFLICT, SyncMerge.decide(true, true));
        assertEquals(SyncMerge.Action.SKIP, SyncMerge.decide(false, false));
    }

    @Test
    void stateRoundTripsThroughItsRef() throws Exception {
        assertFalse(SyncMerge.State.read(repository).recorded);
        SyncMerge.State state =
                new SyncMerge.State(
                        Map.of(A, blob("a0"), B, blob("b0")),
                        Map.of(B, blob("b1")),
                        Set.of(KEY_B, "Data/Rows"),
                        true);
        state.write(repository, inserter);

        SyncMerge.State read = SyncMerge.State.read(repository);
        assertTrue(read.recorded);
        assertEquals(state.base, read.base);
        assertEquals(state.server, read.server);
        assertEquals(state.diverged, read.diverged);
        // The state is kept off every branch, so it is never pushed or shown as history.
        assertNotNull(repository.exactRef(SyncMerge.REF));
        assertTrue(repository.getRefDatabase().getRefsByPrefix("refs/heads/").isEmpty());
    }

    @Test
    void recordedBlobsExistSoGarbageCollectionKeepsThem() throws Exception {
        synced().write(repository, inserter);
        git.gc().call();
        SyncMerge.State read = SyncMerge.State.read(repository);
        for (ObjectId id : read.base.values()) assertTrue(repository.getObjectDatabase().has(id));
    }

    @Test
    void mergeImportsGitChangesAndKeepsThingWorxChanges() throws Exception {
        // Git changed A; ThingWorx changed B; neither changed C, which has no base yet.
        SyncMerge merge = new SyncMerge(inserter, synced(), false, Set.of(KEY_B));
        assertEquals(SyncMerge.Action.IMPORT, merge.decide(A, KEY_A, "IOT", bytes("a1")));
        assertEquals(SyncMerge.Action.KEEP, merge.decide(B, KEY_B, "IOT", bytes("b0")));
        assertEquals(List.of(KEY_A), merge.keys(SyncMerge.Action.IMPORT));
        assertEquals(List.of(KEY_B), merge.keys(SyncMerge.Action.KEEP));

        SyncMerge.State next = merge.finish(List.of());
        assertEquals(blob("a1"), next.base.get(A));
        assertEquals(blob("b0"), next.base.get(B));
        // B is no longer newer than the sync that kept it, so it must stay marked.
        assertEquals(Set.of(KEY_B), next.diverged);
    }

    @Test
    void anEntityChangedOnBothSidesIsAConflictAndKeepsItsBase() throws Exception {
        SyncMerge merge = new SyncMerge(inserter, synced(), false, Set.of(KEY_A));
        assertEquals(SyncMerge.Action.CONFLICT, merge.decide(A, KEY_A, "IOT", bytes("a1")));

        SyncMerge.State next = merge.finish(List.of());
        assertEquals(blob("a0"), next.base.get(A));
        assertEquals(Set.of(KEY_A), next.diverged);

        // Still a conflict at the next sync, though its modified date is no longer newer.
        SyncMerge again = new SyncMerge(inserter, next, false, Set.of());
        assertEquals(SyncMerge.Action.CONFLICT, again.decide(A, KEY_A, "IOT", bytes("a1")));
    }

    @Test
    void anUnchangedEntityIsSkipped() throws Exception {
        SyncMerge merge = new SyncMerge(inserter, synced(), false, Set.of());
        assertEquals(SyncMerge.Action.SKIP, merge.decide(A, KEY_A, "IOT", bytes("a0")));
        assertEquals(synced().base, merge.finish(List.of()).base);
    }

    @Test
    void aFailedImportKeepsItsBaseSoTheNextSyncTriesAgain() throws Exception {
        SyncMerge merge = new SyncMerge(inserter, synced(), false, Set.of());
        merge.decide(A, KEY_A, "IOT", bytes("a1"));
        merge.decide(B, KEY_B, "IOT", bytes("b1"));
        SyncFailures failures = new SyncFailures();
        failures.add("IOT", "Things", "A", "Thing Template not found");

        SyncMerge.State next = merge.finish(failures.list());
        assertEquals(blob("a0"), next.base.get(A));
        assertEquals(blob("b1"), next.base.get(B));

        SyncMerge again = new SyncMerge(inserter, next, false, Set.of());
        assertEquals(SyncMerge.Action.IMPORT, again.decide(A, KEY_A, "IOT", bytes("a1")));
    }

    @Test
    void aWholeProjectFailureKeepsTheBaseOfEveryFileInIt() throws Exception {
        SyncMerge merge = new SyncMerge(inserter, synced(), true, Set.of());
        merge.decide(A, KEY_A, "IOT", bytes("a1"));
        SyncFailures failures = new SyncFailures();
        failures.add("IOT", "", "", "Import failed");
        assertEquals(blob("a0"), merge.finish(failures.list()).base.get(A));
    }

    @Test
    void forceImportsEverythingAndClearsWhatWasKept() throws Exception {
        SyncMerge.State kept =
                new SyncMerge.State(synced().base, Map.of(), Set.of(KEY_A), true);
        SyncMerge merge = new SyncMerge(inserter, kept, true, Set.of(KEY_A));
        assertEquals(SyncMerge.Action.IMPORT, merge.decide(A, KEY_A, "IOT", bytes("a1")));
        SyncMerge.State next = merge.finish(List.of());
        assertEquals(blob("a1"), next.base.get(A));
        assertTrue(next.diverged.isEmpty());
    }

    @Test
    void aThingWorxChangeWithoutAGitFileStaysDiverged() throws Exception {
        SyncMerge merge = new SyncMerge(inserter, synced(), false, Set.of("Things/OnlyInThingWorx"));
        assertEquals(Set.of("Things/OnlyInThingWorx"), merge.finish(List.of()).diverged);
    }

    @Test
    void anExportMarksWhatDiffersFromItsBaseAndRemembersTheContent() throws Exception {
        Map<String, SyncMerge.Exported> exported =
                Map.of(
                        A, new SyncMerge.Exported(KEY_A, blob("a0")),
                        B, new SyncMerge.Exported(KEY_B, blob("b-edited")));
        SyncMerge.State next = synced().afterExport(exported, Map.of());
        assertEquals(Set.of(KEY_B), next.diverged);
        assertEquals(blob("b-edited"), next.server.get(B));
        assertEquals(blob("b0"), next.base.get(B));
    }

    @Test
    void theFirstExportTakesItsBaseFromTheCommittedFiles() throws Exception {
        Map<String, SyncMerge.Exported> exported =
                Map.of(
                        A, new SyncMerge.Exported(KEY_A, blob("a0")),
                        B, new SyncMerge.Exported(KEY_B, blob("b-edited")));
        SyncMerge.State next =
                SyncMerge.State.empty()
                        .afterExport(exported, Map.of(A, blob("a0"), B, blob("b0")));
        assertTrue(next.recorded);
        assertEquals(Set.of(KEY_B), next.diverged);
        assertEquals(blob("b0"), next.base.get(B));
    }

    @Test
    void anExportedChangeCommittedAsIsIsNotAConflict() throws Exception {
        // ThingWorx edited B, Sync from ThingWorx exported it, and it was committed unchanged.
        Map<String, SyncMerge.Exported> exported =
                Map.of(B, new SyncMerge.Exported(KEY_B, blob("b-edited")));
        SyncMerge.State afterExport = synced().afterExport(exported, Map.of());

        SyncMerge merge = new SyncMerge(inserter, afterExport, false, Set.of());
        assertEquals(SyncMerge.Action.SKIP, merge.decide(B, KEY_B, "IOT", bytes("b-edited")));
        SyncMerge.State next = merge.finish(List.of());
        assertTrue(next.diverged.isEmpty());
        assertEquals(blob("b-edited"), next.base.get(B));
        assertFalse(next.server.containsKey(B));
    }

    @Test
    void aReleaseThatLeavesAnExportedEditAloneKeepsTheEdit() throws Exception {
        // ThingWorx edited B and it was exported, but a forced Pull put the committed file back.
        Map<String, SyncMerge.Exported> exported =
                Map.of(B, new SyncMerge.Exported(KEY_B, blob("b-edited")));
        SyncMerge.State afterExport = synced().afterExport(exported, Map.of());
        SyncMerge merge = new SyncMerge(inserter, afterExport, false, Set.of());
        assertEquals(SyncMerge.Action.KEEP, merge.decide(B, KEY_B, "IOT", bytes("b0")));
    }

    @Test
    void entityKeysComeFromTheCollectionAndTheEntityName() {
        assertEquals(
                "Things/IOT.Pump",
                FileRepositoryManager.entityKey(
                        "Things/IOT.Pump.xml",
                        bytes("<Entities><Things><Thing name=\"IOT.Pump\"></Thing></Things></Entities>")));
        assertEquals(
                "Data/IOT.Rows", FileRepositoryManager.entityKey("Data/IOT.Rows.json", bytes("{}")));
    }

    @Test
    void entityFilesSkipHiddenAndLooseFiles() throws Exception {
        Path project = folder.resolve("work").resolve("IOT");
        Files.createDirectories(project.resolve("Things"));
        Files.createDirectories(project.resolve("Data"));
        Files.createDirectories(project.resolve(".jgit-import-1").resolve("Things"));
        Files.writeString(project.resolve("Things").resolve("A.xml"), "a");
        Files.writeString(project.resolve("Data").resolve("Rows.json"), "{}");
        Files.writeString(project.resolve("README.md"), "loose");
        Files.writeString(project.resolve(".jgit-import-1").resolve("Things").resolve("B.xml"), "b");
        assertEquals(
                List.of("Data/Rows.json", "Things/A.xml"),
                FileRepositoryManager.entityFiles(project));
        assertTrue(FileRepositoryManager.entityFiles(new File(folder.toFile(), "none").toPath()).isEmpty());
    }

    @Test
    void mergeModeIsChosenByName() {
        assertTrue(GitRepositoryShape.isMergeMode("Merge"));
        assertTrue(GitRepositoryShape.isMergeMode(" merge "));
        assertFalse(GitRepositoryShape.isMergeMode(""));
        assertFalse(GitRepositoryShape.isMergeMode(null));
        assertFalse(GitRepositoryShape.isMergeMode("Force"));
    }
}
