package org.us_ignite.thingworx.jgit.extension;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Chooses which stored GPG and SSH key entries to remove because they hold no private key.
 *
 * <p>Versions 6.15.0 to 6.20.2 could add such entries on every Sync to ThingWorx; see {@link
 * UserSync}.
 */
final class BlankKeys {
    private BlankKeys() {}

    /** One stored key entry. */
    record Entry(String fingerprint, boolean hasPrivateKey) {}

    /**
     * The indexes of the entries to remove. An entry with a private key is never removed.
     *
     * @param required fingerprints that must not disappear: when none of their entries has a
     *     private key, the first one is kept. A repository that selects a missing GPG key commits
     *     unsigned, while a key without its private key is an error.
     */
    static Set<Integer> toRemove(List<Entry> entries, Set<String> required) {
        Set<String> missing = new HashSet<>();
        for (String fingerprint : required) missing.add(normalize(fingerprint));
        missing.remove("");
        for (Entry entry : entries) {
            if (entry.hasPrivateKey()) missing.remove(normalize(entry.fingerprint()));
        }
        Set<Integer> remove = new TreeSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.hasPrivateKey() || missing.remove(normalize(entry.fingerprint()))) continue;
            remove.add(i);
        }
        return remove;
    }

    private static String normalize(String fingerprint) {
        return fingerprint == null ? "" : fingerprint.trim().toUpperCase(Locale.ROOT);
    }
}
