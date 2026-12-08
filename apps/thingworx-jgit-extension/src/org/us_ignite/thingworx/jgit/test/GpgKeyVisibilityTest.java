package org.us_ignite.thingworx.jgit.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.us_ignite.thingworx.jgit.test.util.ServiceResultAssertions.assertSuccess;
import static org.us_ignite.thingworx.jgit.test.util.ServiceResultAssertions.responseRows;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.us_ignite.thingworx.jgit.test.containers.JGitExtensionTestStack;
import org.us_ignite.thingworx.jgit.test.util.GPGGenerator;
import org.us_ignite.thingworx.testcontainers.TestingCredentials;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
public class GpgKeyVisibilityTest {

    private TestingCredentials credentials;
    private JGitExtensionTestStack stack;
    private String testPrivateKey;
    private String testFingerprint;

    @BeforeAll
    public void beforeAll() throws Exception {
        credentials = new TestingCredentials();
        testPrivateKey = GPGGenerator.generateTestGpgPrivateKey();
        var signer =
                new org.us_ignite.thingworx.jgit.extension.PastedKeyGpgSigner(
                        testPrivateKey, "test-passphrase");
        try {
            testFingerprint = signer.getFingerprint();
        } finally {
            signer.clearSensitiveData();
        }
        stack = new JGitExtensionTestStack(credentials);
    }

    @AfterAll
    public void afterAll() {
        stack.close();
    }

    @Test
    void setAndGetGpgKeyRoundTrip() throws Exception {
        var setBody = new JsonObject();
        setBody.addProperty("GpgPrivateKey", testPrivateKey);
        setBody.addProperty("GpgKeyPassphrase", "test-passphrase");
        setBody.addProperty("GpgKeyFingerprint", testFingerprint);
        setBody.addProperty("GpgKeyLabel", "ci-signing-key");
        var setReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyCreate", setBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var setRes = stack.httpClient.send(setReq, HttpResponse.BodyHandlers.ofString());
        assertTrue(
                setRes.statusCode() == 200 || setRes.statusCode() == 201,
                "SetGpgKey should succeed. Got " + setRes.statusCode() + ": " + setRes.body());
        assertSuccess(setRes.body());

        var getReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyList", "{}")
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var getRes = stack.httpClient.send(getReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(
                200,
                getRes.statusCode(),
                "GetGpgKeys should return 200 after Set. Got "
                        + getRes.statusCode()
                        + ": "
                        + getRes.body());
        assertNotNull(getRes.body());
        var rows = responseRows(getRes.body());
        assertTrue(rows.size() > 0, "Should have at least one GpgKey row: " + getRes.body());
        var firstRow = rows.get(0).getAsJsonObject();
        assertTrue(
                firstRow.has("GpgKeyFingerprint"),
                "Row should have GpgKeyFingerprint field: " + firstRow);
        assertEquals(
                testFingerprint,
                firstRow.get("GpgKeyFingerprint").getAsString(),
                "GpgKeyFingerprint should match the one we set");
        assertTrue(firstRow.has("GpgKeyLabel"), "Row should have GpgKeyLabel field: " + firstRow);
        assertEquals(
                "ci-signing-key",
                firstRow.get("GpgKeyLabel").getAsString(),
                "GpgKeyLabel should match the one we set");
        assertNoSecrets("GpgKeyList", getRes.body());

        var getByLabelBody = new JsonObject();
        getByLabelBody.addProperty("GpgKeyLabel", "ci-signing-key");
        var getByLabelReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyGet", getByLabelBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var getByLabelRes =
                stack.httpClient.send(getByLabelReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(
                200,
                getByLabelRes.statusCode(),
                "GpgKeyGet by label should return 200. Got "
                        + getByLabelRes.statusCode()
                        + ": "
                        + getByLabelRes.body());
        var labelRows = responseRows(getByLabelRes.body());
        assertTrue(
                labelRows.size() > 0, "Get by label should return a row: " + getByLabelRes.body());
        assertEquals(
                testFingerprint,
                labelRows.get(0).getAsJsonObject().get("GpgKeyFingerprint").getAsString(),
                "Get by label should return the matching key");
        assertNoSecrets("GpgKeyGet", getByLabelRes.body());

        // Renaming without resupplying the key must keep the stored key usable.
        var renameBody = new JsonObject();
        renameBody.addProperty("GpgKeyFingerprint", testFingerprint);
        renameBody.addProperty("GpgKeyLabel", "ci-signing-key-renamed");
        renameBody.addProperty("GpgPrivateKey", "");
        renameBody.addProperty("GpgKeyPassphrase", "");
        var renameReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyUpdate", renameBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var renameRes = stack.httpClient.send(renameReq, HttpResponse.BodyHandlers.ofString());
        assertSuccess(renameRes.body());
        var verifyBody = new JsonObject();
        verifyBody.addProperty("GpgKeyLabel", "ci-signing-key-renamed");
        var verifyReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "VerifyGpgKey", verifyBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var verifyRes = stack.httpClient.send(verifyReq, HttpResponse.BodyHandlers.ofString());
        var verifyRows = responseRows(verifyRes.body());
        assertEquals(1, verifyRows.size(), "Renamed key should verify: " + verifyRes.body());
        assertTrue(
                verifyRows.get(0).getAsJsonObject().get("Valid").getAsBoolean(),
                "A blank GpgPrivateKey on update must keep the stored key: " + verifyRes.body());

        var deleteBody = new JsonObject();
        deleteBody.addProperty("GpgKeyLabel", "ci-signing-key-renamed");
        var deleteReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyDelete", deleteBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var deleteRes = stack.httpClient.send(deleteReq, HttpResponse.BodyHandlers.ofString());
        assertNoSecrets("GpgKeyDelete", deleteRes.body());
    }

    /**
     * Key services return fingerprint and label only: no row may carry a value for the private key
     * or passphrase, and the armored key and passphrase must not appear anywhere in the response.
     */
    private void assertNoSecrets(String service, String body) {
        for (var element : responseRows(body)) {
            var row = element.getAsJsonObject();
            for (String field : new String[] {"GpgPrivateKey", "GpgKeyPassphrase"}) {
                assertTrue(
                        !row.has(field)
                                || row.get(field).isJsonNull()
                                || row.get(field).getAsString().isEmpty(),
                        service + " must not return " + field);
            }
        }
        assertTrue(
                !body.contains("BEGIN PGP PRIVATE KEY") && !body.contains("test-passphrase"),
                service + " response must not contain key material");
    }

    @Test
    void deleteByLabelClearsRepositorySigningReferences() throws Exception {
        String fingerprint = testFingerprint;
        String label = "label-delete-signing-test";
        String repoThing = "GIT.Repo.LabelDelete.Test";

        var createBody = new JsonObject();
        createBody.addProperty("GpgPrivateKey", testPrivateKey);
        createBody.addProperty("GpgKeyPassphrase", "test-passphrase");
        createBody.addProperty("GpgKeyFingerprint", fingerprint);
        createBody.addProperty("GpgKeyLabel", label);
        var createReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyCreate", createBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var createRes = stack.httpClient.send(createReq, HttpResponse.BodyHandlers.ofString());
        assertTrue(
                createRes.statusCode() == 200 || createRes.statusCode() == 201,
                "GpgKeyCreate should succeed. Got "
                        + createRes.statusCode()
                        + ": "
                        + createRes.body());

        var credBody = new JsonObject();
        credBody.addProperty("GitCommitterUser", "testuser");
        credBody.addProperty("GitCommitterPassword", "testpass");
        credBody.addProperty("GitCommitterEmail", "test@example.com");
        credBody.addProperty("GitCommitterFullName", "Test User");
        credBody.addProperty("GitThing", repoThing);
        credBody.addProperty("GpgKeyFingerprint", fingerprint);
        var credReq =
                stack.thingworx
                        .serviceRequest(
                                "GIT.Utility.Thing", "GitCredentialCreate", credBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var credRes = stack.httpClient.send(credReq, HttpResponse.BodyHandlers.ofString());
        assertTrue(
                credRes.statusCode() == 200 || credRes.statusCode() == 201,
                "GitCredentialCreate should succeed. Got "
                        + credRes.statusCode()
                        + ": "
                        + credRes.body());

        var deleteBody = new JsonObject();
        deleteBody.addProperty("GpgKeyLabel", label);
        var deleteReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GpgKeyDelete", deleteBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var deleteRes = stack.httpClient.send(deleteReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(
                200,
                deleteRes.statusCode(),
                "GpgKeyDelete by label should succeed. Got "
                        + deleteRes.statusCode()
                        + ": "
                        + deleteRes.body());
        var deletedRows = responseRows(deleteRes.body());
        assertEquals(
                1,
                deletedRows.size(),
                "Delete should return exactly the removed key: " + deleteRes.body());
        assertEquals(
                fingerprint,
                deletedRows.get(0).getAsJsonObject().get("GpgKeyFingerprint").getAsString(),
                "Deleted key row should carry the fingerprint");
        assertEquals(
                label,
                deletedRows.get(0).getAsJsonObject().get("GpgKeyLabel").getAsString(),
                "Deleted key row should carry the label");

        var getBody = new JsonObject();
        getBody.addProperty("GitThing", repoThing);
        var getReq =
                stack.thingworx
                        .serviceRequest("GIT.Utility.Thing", "GitCredentialGet", getBody.toString())
                        .timeout(Duration.ofSeconds(10))
                        .build();
        var getRes = stack.httpClient.send(getReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getRes.statusCode(), "GitCredentialGet should succeed: " + getRes.body());
        var credRows = responseRows(getRes.body());
        assertEquals(1, credRows.size(), "Credential should still exist: " + getRes.body());
        assertEquals(
                "",
                credRows.get(0).getAsJsonObject().get("GpgKeyFingerprint").getAsString(),
                "Delete by label should clear the repository signing reference");
    }

    /** Entries without a private key, as Sync to ThingWorx used to add them, are cleaned up. */
    @Test
    void upgradeRemovesKeysWithoutAPrivateKey() throws Exception {
        var key = new JsonObject();
        key.addProperty("GpgPrivateKey", testPrivateKey);
        key.addProperty("GpgKeyPassphrase", "test-passphrase");
        key.addProperty("GpgKeyLabel", "blank-key-test");
        assertSuccess(callUtility("GpgKeyCreate", key));
        var settings = new JsonObject();
        settings.addProperty("GitThing", "GIT.Repo.BlankKeys.Test");
        settings.addProperty("GitCommitterUser", "testuser");
        settings.addProperty("GpgKeyFingerprint", testFingerprint);
        assertSuccess(callUtility("GitCredentialCreate", settings));

        // Blank copies in front of the real key: only the real key stays, and it still works.
        JsonObject table = storedGpgKeys();
        JsonArray withRealKey = blankRows(testFingerprint, testFingerprint, "DEAD");
        withRealKey.addAll(table.getAsJsonArray("rows"));
        table.add("rows", withRealKey);
        storeGpgKeys(table);
        assertEquals(4, verifyAll().size(), "The blank entries should be stored");
        assertSuccess(callUtility("RunUpgrade", new JsonObject()));
        JsonArray kept = verifyAll();
        assertEquals(1, kept.size(), kept.toString());
        assertTrue(kept.get(0).getAsJsonObject().get("Valid").getAsBoolean(), kept.toString());

        // Only blank copies left: one stays for the key the repository selects.
        table.add("rows", blankRows(testFingerprint, testFingerprint, "DEAD"));
        storeGpgKeys(table);
        assertSuccess(callUtility("RunUpgrade", new JsonObject()));
        kept = verifyAll();
        assertEquals(1, kept.size(), kept.toString());
        JsonObject placeholder = kept.get(0).getAsJsonObject();
        assertEquals(testFingerprint, placeholder.get("GpgKeyFingerprint").getAsString());
        assertFalse(placeholder.get("Valid").getAsBoolean(), kept.toString());

        // Adding the key again replaces the entry that stayed.
        assertSuccess(callUtility("GpgKeyCreate", key));
        kept = verifyAll();
        assertEquals(1, kept.size(), kept.toString());
        assertTrue(kept.get(0).getAsJsonObject().get("Valid").getAsBoolean(), kept.toString());

        var delete = new JsonObject();
        delete.addProperty("GpgKeyFingerprint", testFingerprint);
        assertSuccess(callUtility("GpgKeyDelete", delete));
    }

    private static JsonArray blankRows(String... fingerprints) {
        JsonArray rows = new JsonArray();
        for (String fingerprint : fingerprints) {
            JsonObject row = new JsonObject();
            row.addProperty("GpgKeyFingerprint", fingerprint);
            row.addProperty("GpgPrivateKey", "");
            row.addProperty("GpgKeyPassphrase", "");
            rows.add(row);
        }
        return rows;
    }

    private JsonArray verifyAll() throws Exception {
        var all = new JsonObject();
        all.addProperty("All", true);
        return responseRows(callUtility("VerifyGpgKey", all));
    }

    private String callUtility(String service, JsonObject body) throws Exception {
        return stack.httpClient
                .send(
                        stack.thingworx
                                .serviceRequest("GIT.Utility.Thing", service, body.toString())
                                .timeout(Duration.ofSeconds(60))
                                .build(),
                        HttpResponse.BodyHandlers.ofString())
                .body();
    }

    private JsonObject storedGpgKeys() throws Exception {
        var response =
                stack.httpClient.send(
                        userProperty("UserGpgKeys").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        JsonObject property =
                JsonParser.parseString(response.body())
                        .getAsJsonObject()
                        .getAsJsonArray("rows")
                        .get(0)
                        .getAsJsonObject();
        return property.getAsJsonObject("UserGpgKeys");
    }

    private void storeGpgKeys(JsonObject table) throws Exception {
        JsonObject body = new JsonObject();
        body.add("UserGpgKeys", table);
        var response =
                stack.httpClient.send(
                        userProperty("UserGpgKeys")
                                .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Could not store UserGpgKeys");
    }

    private HttpRequest.Builder userProperty(String name) {
        String login = credentials.thingworxAdminUser + ":" + credentials.thingworxAdminPass;
        return HttpRequest.newBuilder(
                        URI.create(
                                stack.thingworx.getExternalUrl()
                                        + "/Thingworx/Users/"
                                        + credentials.thingworxAdminUser
                                        + "/Properties/"
                                        + name))
                .timeout(Duration.ofSeconds(30))
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(login.getBytes()))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", "TWX-XSRF-TOKEN-VALUE");
    }
}
