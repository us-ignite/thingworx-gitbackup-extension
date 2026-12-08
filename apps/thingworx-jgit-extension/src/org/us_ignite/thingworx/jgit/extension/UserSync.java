package org.us_ignite.thingworx.jgit.extension;

import com.thingworx.entities.utils.UserUtilities;
import com.thingworx.security.users.User;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * Synchronizes Users through Git without touching what each server holds for them.
 *
 * <p>A User's design-time configuration (description, tags, home mashups, project, permissions,
 * avatar) and its non-secret extension properties travel through Git. What is <b>server-local</b>
 * never does, and an import never changes it:
 *
 * <ul>
 *   <li>the password hash ({@code passwordHash*}, {@code password}, {@code plainTextPassword});
 *   <li>account state: {@code enabled}, {@code locked} and {@code lockedTime};
 *   <li>every extension property that is a PASSWORD, or a table with a PASSWORD field, such as the
 *       SSH and GPG key stores and the Git sign-ins; see {@link EntitySecrets}, which does this for
 *       every entity type.
 * </ul>
 *
 * <p><b>Export</b> ({@link #sanitizeExport}) removes the server-local parts. <b>Import</b> ({@link
 * #prepareImport}) builds, for one User, the file the platform imports: the Git copy, with the
 * server-local parts taken from the live user. A User that does not exist yet is created disabled,
 * with a random password nobody knows and without secrets, for an administrator to set a password
 * and enable.
 *
 * <p>An extension property the Git copy does not have keeps its live value.
 */
final class UserSync {
    static final String USERS = SyncExclusions.USERS;

    /** Root attributes of a User that never leave the server. */
    static final List<String> PASSWORD_ATTRIBUTES =
            List.of(
                    "passwordHash",
                    "passwordHashAlgorithm",
                    "passwordHashSaltSizeInBytes",
                    "passwordHashSizeInBytes",
                    "passwordHashIterationCount");

    static final List<String> STATE_ATTRIBUTES = List.of("enabled", "locked", "lockedTime");

    private static final List<String> PLAIN_PASSWORD_ATTRIBUTES =
            List.of("password", "plainTextPassword");

    private static final SecureRandom RANDOM = new SecureRandom();

    private UserSync() {}

    /** One User from Git, as an {@code <Entities>} document holding only that User. */
    record GitUser(String name, String document) {}

    /**
     * The live user's {@code <User>} element as the platform serializes it for a full export,
     * password hash and server-encrypted PASSWORD values included.
     */
    record LiveUser(String userElement) {}

    // ---------------------------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------------------------

    /**
     * Sanitizes every User below {@code folder} in place, see {@link #sanitizeExport(String)}.
     *
     * @return the names of the Users found
     */
    static List<String> sanitizeExportIn(Path folder, EntitySecrets.Definitions definitions)
            throws Exception {
        List<String> names = new ArrayList<>();
        List<File> files = new ArrayList<>();
        FileRepositoryManager.collectXmlFilesOnDisk(folder.toFile(), files);
        for (File file : files) {
            Path path = file.toPath();
            String xml = Files.readString(path, StandardCharsets.UTF_8);
            if (!mayContainUsers(xml)) continue;
            String sanitized = sanitizeExport(xml, definitions, names);
            if (!sanitized.equals(xml)) Files.writeString(path, sanitized, StandardCharsets.UTF_8);
        }
        return names;
    }

    /**
     * Returns the XML with the server-local attributes and the secret extension properties removed
     * from every User, or the text unchanged when it holds no User.
     */
    static String sanitizeExport(
            String xml, EntitySecrets.Definitions definitions, List<String> names)
            throws Exception {
        Document document = EntitySecrets.parse(xml);
        boolean found = false;
        for (Element user : users(document)) {
            found = true;
            if (names != null) names.add(user.getAttribute("name"));
            for (String attribute : PASSWORD_ATTRIBUTES) user.removeAttribute(attribute);
            for (String attribute : PLAIN_PASSWORD_ATTRIBUTES) user.removeAttribute(attribute);
            for (String attribute : STATE_ATTRIBUTES) user.removeAttribute(attribute);
            EntitySecrets.remove(user, definitions);
        }
        // The file goes to Git: keep the exporter's format so only the removed lines differ.
        return found ? PlatformXml.format(document) : xml;
    }

    // ---------------------------------------------------------------------------------------
    // Import
    // ---------------------------------------------------------------------------------------

    /**
     * Takes the Users out of the XML files below {@code folder}, one document per User. Files that
     * {@code include} rejects, given their path relative to {@code folder} with {@code /}
     * separators, are skipped.
     */
    static List<GitUser> collect(Path folder, Predicate<String> include) throws Exception {
        List<GitUser> users = new ArrayList<>();
        List<File> files = new ArrayList<>();
        FileRepositoryManager.collectXmlFilesOnDisk(folder.toFile(), files);
        for (File file : files) {
            String relative = folder.relativize(file.toPath()).toString().replace('\\', '/');
            if (!include.test(relative)) continue;
            String xml = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            if (!mayContainUsers(xml)) continue;
            users.addAll(split(xml));
        }
        return users;
    }

    /** One document per User in {@code xml}, each with the original {@code <Entities>} header. */
    static List<GitUser> split(String xml) throws Exception {
        Document source = EntitySecrets.parse(xml);
        List<GitUser> result = new ArrayList<>();
        for (Element user : users(source)) {
            Document single = EntitySecrets.parse(xml);
            Element root = single.getDocumentElement();
            while (root.getFirstChild() != null) root.removeChild(root.getFirstChild());
            Element collection = single.createElement(USERS);
            collection.appendChild(single.importNode(user, true));
            root.appendChild(collection);
            result.add(new GitUser(user.getAttribute("name"), EntitySecrets.serialize(single)));
        }
        return result;
    }

    /**
     * The document to import for one User: the Git copy with the server-local parts of {@code
     * live}, or, when {@code live} is {@code null}, a disabled new User with a random password.
     */
    static String prepareImport(GitUser user, LiveUser live, EntitySecrets.Definitions definitions)
            throws Exception {
        return prepareImport(user, live, definitions, randomPassword());
    }

    static String prepareImport(
            GitUser user, LiveUser live, EntitySecrets.Definitions definitions, String newPassword)
            throws Exception {
        Document document = EntitySecrets.parse(user.document());
        EntitySecrets.markEncrypted(document);
        List<Element> users = users(document);
        if (users.size() != 1) {
            throw new IllegalArgumentException("Expected one User in the document for " + user);
        }
        Element target = users.get(0);
        for (String attribute : PASSWORD_ATTRIBUTES) target.removeAttribute(attribute);
        for (String attribute : PLAIN_PASSWORD_ATTRIBUTES) target.removeAttribute(attribute);
        for (String attribute : STATE_ATTRIBUTES) target.removeAttribute(attribute);
        // Git never holds a usable secret, and a table without its secrets is broken.
        EntitySecrets.remove(target, definitions);

        if (live == null) {
            target.setAttribute("plainTextPassword", newPassword);
            target.setAttribute("enabled", "false");
            target.setAttribute("locked", "false");
            return EntitySecrets.serialize(document);
        }

        Element liveUser =
                (Element)
                        document.importNode(
                                EntitySecrets.parse(live.userElement()).getDocumentElement(), true);
        // The platform keeps the live hash for an existing user on 10.x but reads it from the
        // file on 9.x, so the file always carries the live hash.
        for (String attribute : PASSWORD_ATTRIBUTES) copyAttribute(liveUser, target, attribute);
        for (String attribute : STATE_ATTRIBUTES) copyAttribute(liveUser, target, attribute);
        EntitySecrets.restore(target, liveUser, definitions);
        return EntitySecrets.serialize(document);
    }

    private static void copyAttribute(Element from, Element to, String attribute) {
        if (from.hasAttribute(attribute)) to.setAttribute(attribute, from.getAttribute(attribute));
    }

    // ---------------------------------------------------------------------------------------
    // Live users (platform access)
    // ---------------------------------------------------------------------------------------

    /** The live user named {@code name}, or {@code null} when it does not exist. */
    static LiveUser readLive(String name) throws Exception {
        User user = UserUtilities.findUser(name);
        return user == null ? null : new LiveUser(EntitySecrets.readLive(user));
    }

    /** A random password that satisfies the platform's default password rules. */
    static String randomPassword() {
        String[] classes = {
            "ABCDEFGHJKLMNPQRSTUVWXYZ", "abcdefghijkmnopqrstuvwxyz", "23456789", "!#%*+-=?@_"
        };
        StringBuilder password = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            String characters = classes[i % classes.length];
            password.append(characters.charAt(RANDOM.nextInt(characters.length())));
        }
        return password.toString();
    }

    // ---------------------------------------------------------------------------------------
    // XML helpers
    // ---------------------------------------------------------------------------------------

    private static final java.util.regex.Pattern USERS_COLLECTION =
            java.util.regex.Pattern.compile("<" + USERS + "[\\s/>]");

    static boolean mayContainUsers(String xml) {
        return xml != null && USERS_COLLECTION.matcher(xml).find();
    }

    private static List<Element> users(Document document) {
        List<Element> result = new ArrayList<>();
        Element root = document.getDocumentElement();
        if (!"Entities".equals(root.getTagName())) return result;
        for (Element collection : EntitySecrets.children(root, USERS)) {
            result.addAll(EntitySecrets.children(collection, "User"));
        }
        return result;
    }
}
