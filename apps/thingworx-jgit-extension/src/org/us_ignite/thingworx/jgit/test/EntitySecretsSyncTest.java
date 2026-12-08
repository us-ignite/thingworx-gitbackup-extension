package org.us_ignite.thingworx.jgit.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.us_ignite.thingworx.jgit.test.util.ServiceResultAssertions.assertSuccess;
import static org.us_ignite.thingworx.jgit.test.util.ServiceResultAssertions.responseRows;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.us_ignite.thingworx.jgit.test.containers.JGitExtensionTestStack;
import org.us_ignite.thingworx.testcontainers.TestingCredentials;

/**
 * Syncs entities that hold PASSWORD values out of ThingWorx and back in, and checks that Git never
 * gets the values and the server never loses them.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntitySecretsSyncTest {
    private static final String PROJECT = "Secrets";
    private static final String REPOSITORY = "SecretsRepo";

    private final HttpClient httpClient = HttpClient.newBuilder().build();
    private final TestingCredentials credentials = new TestingCredentials();
    private JGitExtensionTestStack stack;

    @BeforeAll
    void createEntitiesWithSecrets() throws Exception {
        stack = new JGitExtensionTestStack(credentials);
        service("Resources/EntityServices", "CreateProject", "{'name':'Secrets'}");

        service(
                "Resources/EntityServices",
                "CreateDataShape",
                "{'name':'Secrets.Shape','projectName':'Secrets','fields':{'dataShape':"
                        + "{'fieldDefinitions':{}},'rows':[]}}");
        addField("k", "STRING", true);
        addField("note", "STRING", false);
        addField("secret", "PASSWORD", false);

        createThing("Secrets.Thing", "GenericThing");
        addProperty("plain", "STRING", "");
        addProperty("password", "PASSWORD", "");
        addProperty("table", "INFOTABLE", "Secrets.Shape");
        service("Things/Secrets.Thing", "RestartThing", "{}");
        service(
                "Things/Secrets.Thing",
                "AddConfigurationTableDefinition",
                "{'name':'Logins','description':'','dataShapeName':'Secrets.Shape',"
                        + "'isMultiRow':true,'isHidden':false,'ordinal':1,'category':''}");
        setProperty("Things/Secrets.Thing", "plain", "{'plain':'before'}");
        setProperty("Things/Secrets.Thing", "password", "{'password':'" + encrypt("one") + "'}");
        JsonObject logins = table("Things/Secrets.Thing", "Logins");
        logins.add("rows", rows("login", encrypt("two")));
        setTable("Things/Secrets.Thing", "Logins", logins);
        JsonObject value = new JsonObject();
        logins.add("rows", rows("row", encrypt("three")));
        value.add("table", logins);
        setProperty("Things/Secrets.Thing", "table", value.toString());

        createThing("Secrets.Database", "Database");
        JsonObject connection = table("Things/Secrets.Database", "ConnectionInfo");
        JsonObject settings = connection.getAsJsonArray("rows").get(0).getAsJsonObject();
        settings.addProperty("userName", "dbuser");
        settings.addProperty("password", encrypt("four"));
        setTable("Things/Secrets.Database", "ConnectionInfo", connection);

        createThing("Secrets.DataTable", "DataTable");
        service("Things/Secrets.DataTable", "SetDataShape", "{'name':'Secrets.Shape'}");
        service("Things/Secrets.DataTable", "EnableThing", "{}");
        service("Things/Secrets.DataTable", "RestartThing", "{}");
        JsonObject entry = new JsonObject();
        logins.add("rows", rows("entry", encrypt("five")));
        entry.add("values", logins);
        entry.addProperty("sourceType", "Thing");
        service("Things/Secrets.DataTable", "AddDataTableEntries", entry.toString());

        service(
                "Resources/EntityServices",
                "CreateUser",
                "{'name':'secrets.user','password':'S3cret!Passw0rd#123'}");
        service("Users/secrets.user", "SetProjectName", "{'projectName':'Secrets'}");
        assertSuccess(service("Things/GIT.Utility.Thing", "SshKeyGenerate", "{}"));
        JsonObject keys = new JsonObject();
        keys.add(
                "UserSshKeys",
                JsonParser.parseString(
                        property("Users/" + credentials.thingworxAdminUser, "UserSshKeys")));
        setProperty("Users/secrets.user", "UserSshKeys", keys.toString());

        assertSuccess(
                service(
                        "Things/GIT.Utility.Thing",
                        "RepositoryCreate",
                        "{'RepoName':'SecretsRepo','BranchName':'main','GitRepoURL':'http://gitea:3000/"
                                + credentials.giteaUser
                                + "/"
                                + credentials.repoName
                                + ".git','TrackedProjects':{'dataShape':{'fieldDefinitions':{"
                                + "'ProjectName':{'name':'ProjectName','baseType':'STRING'}}},"
                                + "'rows':[{'ProjectName':'Secrets'}]},'GitCommitterUser':'"
                                + credentials.giteaUser
                                + "','GitCommitterPassword':'"
                                + credentials.giteaPass
                                + "','GitCommitterEmail':'a@example.com','GitCommitterFullName':'A'}"));
        assertSuccess(
                repository(
                        "AddTrackedDataTable",
                        "{'ProjectName':'Secrets','DataTableName':'Secrets.DataTable'}"));
    }

    @AfterAll
    void close() {
        if (stack != null) stack.close();
    }

    @Test
    void secretsStayOnTheServerAndOutOfGit() throws Exception {
        Map<String, String> before = secrets();
        before.forEach((name, secret) -> assertTrue(secret.length() > 20, name + " is not set"));

        for (int sync = 1; sync <= 2; sync++) {
            sync("SyncFromThingWorx");
            assertSuccess(repository("Add", "{'All':true}"));
            String thing = file("Secrets.Thing.xml");
            assertTrue(thing.contains("before"), thing);
            assertFalse(thing.contains("<password>"), thing);
            assertFalse(thing.contains("<table>"), thing);
            assertFalse(thing.contains("login"), thing);
            String database = file("Secrets.Database.xml");
            assertTrue(database.contains("dbuser"), database);
            assertFalse(file("secrets.user.xml").contains("UserSshKeys"));
            String dataTable = file("Secrets.DataTable.json");
            assertTrue(dataTable.contains("entry") && dataTable.contains("a note"), dataTable);
            assertFalse(dataTable.contains("\"secret\""), dataTable);
            String everything = thing + database + file("secrets.user.xml") + dataTable;
            before.forEach((name, secret) -> assertFalse(everything.contains(secret), name));

            // Not a secret, so Git's value replaces it.
            setProperty("Things/Secrets.Thing", "plain", "{'plain':'changed'}");
            sync("SyncToThingWorx");
            assertEquals(before, secrets(), "Secrets changed by sync " + sync);
            assertEquals("\"before\"", property("Things/Secrets.Thing", "plain"));
            assertEquals(
                    "dbuser",
                    table("Things/Secrets.Database", "ConnectionInfo")
                            .getAsJsonArray("rows")
                            .get(0)
                            .getAsJsonObject()
                            .get("userName")
                            .getAsString());
        }
    }

    /** Runs a sync and requires that no item failed. */
    private void sync(String service) throws Exception {
        String result = repository(service, "{}");
        assertSuccess(result);
        assertEquals("[]", responseRows(result).toString(), service);
    }

    /** Every live secret in its encrypted form, which only changes when it is written again. */
    private Map<String, String> secrets() throws Exception {
        Map<String, String> secrets = new TreeMap<>();
        secrets.put(
                "property",
                JsonParser.parseString(property("Things/Secrets.Thing", "password")).getAsString());
        secrets.put("table", secret(property("Things/Secrets.Thing", "table"), "secret"));
        secrets.put(
                "multi-row configuration",
                secret(table("Things/Secrets.Thing", "Logins").toString(), "secret"));
        secrets.put(
                "database",
                secret(table("Things/Secrets.Database", "ConnectionInfo").toString(), "password"));
        secrets.put(
                "user SSH key",
                secret(property("Users/secrets.user", "UserSshKeys"), "SshPrivateKey"));
        secrets.put(
                "data table",
                secret(service("Things/Secrets.DataTable", "GetDataTableEntries", "{}"), "secret"));
        return secrets;
    }

    private static String secret(String table, String field) {
        JsonArray rows = JsonParser.parseString(table).getAsJsonObject().getAsJsonArray("rows");
        if (rows.size() != 1) return rows.size() + " rows";
        var value = rows.get(0).getAsJsonObject().get(field);
        return value == null ? "" : value.getAsString();
    }

    private static JsonArray rows(String key, String secret) {
        JsonObject row = new JsonObject();
        row.addProperty("k", key);
        row.addProperty("note", "a note");
        row.addProperty("secret", secret);
        JsonArray rows = new JsonArray();
        rows.add(row);
        return rows;
    }

    private void addField(String name, String type, boolean key) throws Exception {
        service(
                "DataShapes/Secrets.Shape",
                "AddFieldDefinition",
                "{'name':'"
                        + name
                        + "','type':'"
                        + type
                        + "','ordinal':1,'primaryKey':"
                        + key
                        + "}");
    }

    private void createThing(String name, String template) throws Exception {
        service(
                "Resources/EntityServices",
                "CreateThing",
                "{'name':'"
                        + name
                        + "','projectName':'Secrets','thingTemplateName':'"
                        + template
                        + "'}");
        service("Things/" + name, "EnableThing", "{}");
        service("Things/" + name, "RestartThing", "{}");
    }

    private void addProperty(String name, String type, String dataShape) throws Exception {
        service(
                "Things/Secrets.Thing",
                "AddPropertyDefinition",
                "{'name':'"
                        + name
                        + "','type':'"
                        + type
                        + "','dataShape':'"
                        + dataShape
                        + "','persistent':true,'readOnly':false}");
    }

    private String encrypt(String text) throws Exception {
        return JsonParser.parseString(
                        service(
                                "Resources/EncryptionServices",
                                "EncryptPropertyValue",
                                "{'data':'" + text + "'}"))
                .getAsJsonObject()
                .getAsJsonArray("rows")
                .get(0)
                .getAsJsonObject()
                .get("result")
                .getAsString();
    }

    private JsonObject table(String entity, String name) throws Exception {
        return JsonParser.parseString(
                        service(entity, "GetConfigurationTable", "{'tableName':'" + name + "'}"))
                .getAsJsonObject();
    }

    private void setTable(String entity, String name, JsonObject table) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("tableName", name);
        body.addProperty("persistent", true);
        body.add("configurationTable", table);
        service(entity, "SetConfigurationTable", body.toString());
    }

    private String property(String entity, String name) throws Exception {
        return JsonParser.parseString(send(request(entity + "/Properties/" + name).GET()))
                .getAsJsonObject()
                .getAsJsonArray("rows")
                .get(0)
                .getAsJsonObject()
                .get(name)
                .toString();
    }

    private void setProperty(String entity, String name, String body) throws Exception {
        send(request(entity + "/Properties/" + name).PUT(json(body)));
    }

    private String repository(String service, String body) throws Exception {
        return service("Things/" + REPOSITORY, service, body);
    }

    private String service(String entity, String service, String body) throws Exception {
        return send(request(entity + "/Services/" + service).POST(json(body)));
    }

    /** Test bodies use single quotes; real JSON, which has none, passes through unchanged. */
    private static HttpRequest.BodyPublisher json(String body) {
        return HttpRequest.BodyPublishers.ofString(
                body.startsWith("{'") ? body.replace('\'', '"') : body);
    }

    /** A file of the repository's working tree. */
    private String file(String name) throws Exception {
        var result =
                stack.thingworx.execInContainer(
                        "sh",
                        "-c",
                        "cat \"$(find /ThingworxStorage -path '*"
                                + PROJECT
                                + "*' -name '"
                                + name
                                + "' -not -path '*/.jgit-*' | head -n 1)\"");
        assertEquals(0, result.getExitCode(), name + " not found: " + result.getStderr());
        return result.getStdout();
    }

    private HttpRequest.Builder request(String path) {
        String login = credentials.thingworxAdminUser + ":" + credentials.thingworxAdminPass;
        return HttpRequest.newBuilder(
                        URI.create(stack.thingworx.getExternalUrl() + "/Thingworx/" + path))
                .timeout(Duration.ofMinutes(2))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", "TWX-XSRF-TOKEN-VALUE")
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(login.getBytes()));
    }

    private String send(HttpRequest.Builder builder) throws Exception {
        HttpRequest request = builder.build();
        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), request.uri() + ": " + response.body());
        return response.body();
    }
}
