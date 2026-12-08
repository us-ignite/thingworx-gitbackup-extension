package org.us_ignite.thingworx.jgit.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.us_ignite.thingworx.jgit.extension.BlankKeys.Entry;

class BlankKeysTest {
    private static Entry blank(String fingerprint) {
        return new Entry(fingerprint, false);
    }

    private static Entry stored(String fingerprint) {
        return new Entry(fingerprint, true);
    }

    @Test
    void blankCopiesGoAndTheRealKeyStays() {
        List<Entry> keys = List.of(blank("AA"), blank("AA"), stored("AA"), stored("BB"));
        assertEquals(Set.of(0, 1), BlankKeys.toRemove(keys, Set.of()));
        assertEquals(Set.of(0, 1), BlankKeys.toRemove(keys, Set.of("AA")));
    }

    @Test
    void everyBlankEntryGoesWhenNoRepositorySelectsIt() {
        List<Entry> keys = List.of(blank("AA"), blank("AA"), blank(""), blank(null));
        assertEquals(Set.of(0, 1, 2, 3), BlankKeys.toRemove(keys, Set.of("", "BB")));
    }

    /** Removing the last entry of a selected GPG key would make its commits unsigned. */
    @Test
    void oneBlankEntryStaysForASelectedKey() {
        List<Entry> keys = List.of(blank(" aa "), blank("AA"), blank("BB"));
        assertEquals(Set.of(1, 2), BlankKeys.toRemove(keys, Set.of("AA")));
    }

    @Test
    void entriesWithAPrivateKeyAreNeverRemoved() {
        List<Entry> keys = List.of(stored("AA"), stored("AA"), stored(""));
        assertEquals(Set.of(), BlankKeys.toRemove(keys, Set.of()));
    }
}
