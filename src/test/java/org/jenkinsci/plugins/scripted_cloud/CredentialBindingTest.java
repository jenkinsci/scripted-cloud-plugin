package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.jenkinsci.plugins.scripted_cloud.TestUtil.bindings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jvnet.hudson.test.JenkinsMatchers.hasKind;

import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.CredentialsUnavailableException;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.BaseStandardCredentials;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.model.Computer;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.jenkinsci.plugins.plaincredentials.impl.FileCredentialsImpl;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Credentials of a template, as its commands get them. */
@WithJenkins
class CredentialBindingTest extends AbstractLocalAgentsTest {

    private static final String TOKEN = "t0ken-0123456789abcdef";

    private static final String PASSWORD = "hunter2-correct-horse";

    private static final String PASSPHRASE = "open-sesame-please";

    private static final String KEY =
            "-----BEGIN OPENSSH PRIVATE KEY-----\nnot+really+a+key\n-----END OPENSSH PRIVATE KEY-----";

    @AutoClose
    private final LogRecorder logs =
            new LogRecorder().recordPackage(ScriptedCloud.class, Level.FINE).capture(1000);

    private CredentialsStore store;

    @BeforeEach
    void lookupStore() {
        store = CredentialsProvider.lookupStores(r.jenkins).iterator().next();
    }

    private <C extends Credentials> C add(C credentials) throws IOException {
        assertTrue(store.addCredentials(Domain.global(), credentials));
        return credentials;
    }

    private StringCredentialsImpl token(String id, String value) {
        return new StringCredentialsImpl(CredentialsScope.GLOBAL, id, null, Secret.fromString(value));
    }

    private static UsernamePasswordCredentialsImpl login(String id, String username, String password) throws Exception {
        return new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, id, null, username, password);
    }

    private static BasicSSHUserPrivateKey key(String id, String username, String passphrase) {
        // Kept from jobs, and still there for the commands.
        return new BasicSSHUserPrivateKey(
                CredentialsScope.SYSTEM,
                id,
                username,
                new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource(KEY),
                passphrase,
                null);
    }

    private static FileCredentialsImpl file(String id, String name, String content) {
        return new FileCredentialsImpl(
                CredentialsScope.GLOBAL,
                id,
                null,
                name,
                SecretBytes.fromBytes(content.getBytes(StandardCharsets.UTF_8)));
    }

    /** Has a command write what it was given to a file, one variable to a line, and copy the files next to it. */
    private static String dump(Path to) {
        StringBuilder script = new StringBuilder();
        for (String variable :
                List.of("TOKEN", "LOGIN", "LOGIN_USR", "LOGIN_PSW", "KEY_USR", "KEY_PSW", "KEY", "CONFIG")) {
            script.append(Script.append(variable + "=$" + variable, to));
        }
        for (String variable : List.of("KEY", "CONFIG")) {
            script.append(Script.of("cat \"$" + variable + "\"", "@type \"%" + variable + "%\""))
                    .append(" > " + Script.quote(copy(to, variable)) + "\n");
        }
        return script.toString();
    }

    private static Path copy(Path dump, String variable) {
        return dump.resolveSibling(dump.getFileName() + "-" + variable);
    }

    /** Checks the variables and the content of the files, and returns the paths of the files. */
    private static List<Path> assertDumped(Path dump, String token) throws IOException {
        List<String> lines = Files.readAllLines(dump);
        assertEquals(
                List.of(
                        "TOKEN=" + token,
                        "LOGIN=alice:" + PASSWORD,
                        "LOGIN_USR=alice",
                        "LOGIN_PSW=" + PASSWORD,
                        "KEY_USR=root",
                        "KEY_PSW=" + PASSPHRASE),
                lines.subList(0, 6));
        assertEquals(KEY + "\n", Files.readString(copy(dump, "KEY")));
        assertEquals("region: north", Files.readString(copy(dump, "CONFIG")));
        assertThat(lines.get(6), startsWith("KEY="));
        assertThat(lines.get(7), startsWith("CONFIG="));
        List<Path> paths = List.of(
                Path.of(lines.get(6).substring("KEY=".length())),
                Path.of(lines.get(7).substring("CONFIG=".length())));
        assertEquals("clouds.yaml", paths.get(1).getFileName().toString());
        Path root = AgentStateDirectory.get().root().toPath().toAbsolutePath();
        for (Path path : paths) {
            assertTrue(path.isAbsolute(), path.toString());
            assertThat(
                    "in a directory of its own, not that of the agent",
                    root.relativize(path).getName(0).toString(),
                    startsWith(".credentials-"));
            assertFalse(Files.exists(path), "gone when the command has ended");
        }
        return paths;
    }

    private static List<String> credentialDirectories() {
        String[] names = AgentStateDirectory.get().root().list((dir, name) -> name.startsWith("."));
        return names == null ? List.of() : List.of(names);
    }

    @Test
    void bothCommandsGetVariablesByTypeOfCredential() throws Exception {
        StringCredentialsImpl token = add(token("api-token", TOKEN));
        add(login("registry", "alice", PASSWORD));
        BasicSSHUserPrivateKey key = add(key("hypervisor", "root", PASSPHRASE));
        add(file("openstack", "clouds.yaml", "region: north"));
        template.setCredentials(
                bindings("TOKEN", "api-token", "LOGIN", "registry", "KEY", "hypervisor", "CONFIG", "openstack"));
        Path provisionDump = agents.file("provision-dump");
        Path destroyDump = agents.file("destroy-dump");
        String leak = Script.echo("token $TOKEN login $LOGIN user $LOGIN_USR password $LOGIN_PSW passphrase $KEY_PSW");
        template.setProvisionCommand(dump(provisionDump) + leak + agents.provisionCommand());
        template.setDestroyCommand(dump(destroyDump) + agents.destroyCommand());

        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        List<Path> provisionPaths = assertDumped(provisionDump, TOKEN);
        assertThat(credentialDirectories(), empty());
        Computer computer = r.jenkins.getComputer(agent);
        assertNotNull(computer);
        // The agent is ready a moment before the output of the command is back in its log.
        await().atMost(Duration.ofSeconds(10))
                .until(
                        computer::getLog,
                        containsString("token **** login **** user alice password **** passphrase ****"));
        String log = computer.getLog();
        assertThat(
                log,
                containsString("Masking supported pattern matches of "
                        + Script.of(
                                "$TOKEN or $LOGIN or $LOGIN_PSW or $KEY_PSW",
                                "%TOKEN% or %LOGIN% or %LOGIN_PSW% or %KEY_PSW%")));
        for (String secret : List.of(TOKEN, PASSWORD, PASSPHRASE)) {
            assertThat(log, not(containsString(secret)));
        }
        assertNotNull(CredentialsProvider.getFingerprintOf(token), "use is recorded");
        assertNotNull(CredentialsProvider.getFingerprintOf(key));

        // The destroy command gets what the credential is by then.
        String rotated = "t0ken-rotated-fedcba9876543210";
        assertTrue(store.updateCredentials(Domain.global(), token, token("api-token", rotated)));
        TestUtil.agent(r, agent).terminate();

        TestUtil.awaitDestroyed(agent);
        assertThat(agents.destroyed(), contains(agent));
        List<Path> destroyPaths = assertDumped(destroyDump, rotated);
        assertThat("a new directory for each command", destroyPaths, not(hasItem(provisionPaths.get(0))));
        assertThat(credentialDirectories(), empty());
    }

    /** Nothing was created, so there is nothing to destroy, and no record that would be tried over and over. */
    @Test
    void provisioningFailsWithoutRunningAnyCommandWhenCredentialIsMissing() throws Exception {
        template.setCredentials(bindings("TOKEN", "absent"));

        TestUtil.addAgent(r, "local-aaaaa", cloud, template);

        TestUtil.awaitNodeRemoved(r, "local-aaaaa");
        assertThat(agents.provisioned(), empty());
        assertThat(agents.destroyed(), empty());
        assertFalse(TestUtil.hasRecord("local-aaaaa"));
        assertThat(TestUtil.warnings(logs), hasItem(containsString("There is no credential with the ID absent")));
    }

    /** Likewise if it is the variables of the plugin itself that cannot be worked out. */
    @Test
    void provisioningLeavesNoRecordWhenThereIsNoUrlForAgents() throws Exception {
        JenkinsLocationConfiguration.get().setUrl(null);

        TestUtil.addAgent(r, "local-aaaaa", cloud, template);

        TestUtil.awaitNodeRemoved(r, "local-aaaaa");
        assertThat(agents.provisioned(), empty());
        assertThat(agents.destroyed(), empty());
        assertFalse(TestUtil.hasRecord("local-aaaaa"));
    }

    @Test
    void destroyCommandWaitsForCredentialThatIsMissing() throws Exception {
        StringCredentialsImpl token = add(token("api-token", TOKEN));
        template.setCredentials(bindings("TOKEN", "api-token"));
        Path used = agents.file("used");
        template.setDestroyCommand(Script.append("$TOKEN", used) + agents.destroyCommand());
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        assertTrue(store.removeCredentials(Domain.global(), token));

        TestUtil.agent(r, agent).terminate();

        assertNull(r.jenkins.getNode(agent));
        // Kept as the record of what is left to destroy.
        AgentStateDirectory.Record record = TestUtil.awaitDestroyFailed(agent);
        assertThat(agents.destroyed(), empty());
        assertThat(record.lastFailure(), containsString("There is no credential with the ID api-token"));

        TestUtil.collectGarbage();
        assertThat(agents.destroyed(), empty());
        assertTrue(TestUtil.hasRecord(agent));

        add(token("api-token", TOKEN));
        TestUtil.collectGarbage();

        assertThat(agents.destroyed(), contains(agent));
        assertEquals(TOKEN, Files.readString(used).trim());
        assertFalse(TestUtil.hasRecord(agent));
    }

    /** Credentials that are kept elsewhere are there, but cannot be read while their store is out of reach. */
    @Test
    void failureToReadCredentialIsRecorded() throws Exception {
        StringCredentialsImpl reachable = add(token("remote", TOKEN));
        template.setCredentials(bindings("TOKEN", "remote"));
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        UnavailableCredentials unavailable = new UnavailableCredentials("remote");
        assertTrue(store.updateCredentials(Domain.global(), reachable, unavailable));

        TestUtil.agent(r, agent).terminate();

        assertNull(r.jenkins.getNode(agent));
        AgentStateDirectory.Record record = TestUtil.awaitDestroyFailed(agent);
        assertThat(agents.destroyed(), empty());
        assertThat(record.lastFailure(), containsString("The store is out of reach"));

        assertTrue(store.updateCredentials(Domain.global(), unavailable, reachable));
        TestUtil.collectGarbage();
        assertThat(agents.destroyed(), contains(agent));
    }

    @Test
    void failureToReadCredentialFailsLaunch() throws Exception {
        add(new UnavailableCredentials("remote"));
        template.setCredentials(bindings("TOKEN", "remote"));

        TestUtil.addAgent(r, "local-aaaaa", cloud, template);
        TestUtil.awaitNodeRemoved(r, "local-aaaaa");
        assertThat(agents.provisioned(), empty());
        assertFalse(TestUtil.hasRecord("local-aaaaa"));
    }

    @Test
    void secretsAreMaskedInWhatIsLoggedOfDestroyCommandThatFails() throws Exception {
        add(token("api-token", TOKEN));
        template.setCredentials(bindings("TOKEN", "api-token"));
        Path reachable = agents.file("reachable");
        template.setDestroyCommand(Script.unlessExists(
                        reachable, Script.echo("curl -H 'Authorization: Bearer $TOKEN' failed") + "exit 3\n")
                + agents.destroyCommand());
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        TestUtil.agent(r, agent).terminate();

        AgentStateDirectory.Record record = TestUtil.awaitDestroyFailed(agent);
        List<String> messages = logs.getMessages();
        assertThat(messages, hasItem(containsString("Authorization: Bearer ****")));
        assertThat(messages, not(hasItem(containsString(TOKEN))));
        assertThat(record.lastFailure(), not(containsString(TOKEN)));
        assertThat(credentialDirectories(), empty());

        Files.createFile(reachable);
        TestUtil.collectGarbage();
        assertFalse(TestUtil.hasRecord(agent));
    }

    @Test
    void filesAreForOwnerOnlyAndGoWithTheBinding() throws Exception {
        add(key("hypervisor", "root", null));
        add(file("openstack", "../etc/clouds.yaml", "region: north"));
        add(file("nameless", "..", "x"));
        Path keyFile;
        Path directory;
        try (BoundCredentials bound =
                BoundCredentials.bind(bindings("KEY", "hypervisor", "A", "openstack", "B", "nameless"), null)) {
            EnvVars env = bound.env();
            assertEquals(Set.of("KEY", "KEY_USR", "KEY_PSW", "A", "B"), env.keySet());
            assertEquals("root", env.get("KEY_USR"));
            assertEquals("", env.get("KEY_PSW"), "no passphrase");
            keyFile = Path.of(env.get("KEY"));
            assertEquals(KEY + "\n", Files.readString(keyFile));
            directory = keyFile.getParent().getParent();
            assertEquals(AgentStateDirectory.get().root().toPath().toAbsolutePath(), directory.getParent());
            if (AgentStateDirectory.POSIX) {
                assertEquals(PosixFilePermissions.fromString("r--------"), Files.getPosixFilePermissions(keyFile));
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
            }
            // Whatever name a file was uploaded under, it stays in its place.
            assertEquals(directory.resolve("A").resolve("clouds.yaml"), Path.of(env.get("A")));
            assertEquals(directory.resolve("B").resolve("file"), Path.of(env.get("B")));
            assertThat(bound.secrets(), empty());
            assertThat(TestUtil.recordNames(), empty());
        }
        assertFalse(Files.exists(directory));
    }

    @Test
    void usernameIsSecretOnlyIfCredentialSaysSo() throws Exception {
        UsernamePasswordCredentialsImpl hidden = login("hidden", "bob-the-builder", PASSWORD);
        hidden.setUsernameSecret(true);
        add(hidden);
        add(login("shown", "alice", PASSWORD));
        try (BoundCredentials bound = BoundCredentials.bind(bindings("H", "hidden", "S", "shown"), null)) {
            assertThat(
                    bound.secrets(),
                    containsInAnyOrder(
                            "bob-the-builder:" + PASSWORD, "bob-the-builder", PASSWORD, "alice:" + PASSWORD, PASSWORD));
            assertEquals(
                    "Masking supported pattern matches of $H or $H_USR or $H_PSW or $S or $S_PSW",
                    bound.maskingNotice(false));
            assertEquals(
                    "Masking supported pattern matches of %H% or %H_USR% or %H_PSW% or %S% or %S_PSW%",
                    bound.maskingNotice(true));
        }
        try (BoundCredentials bound = BoundCredentials.bind(List.of(), null)) {
            assertNull(bound.maskingNotice(false));
            assertTrue(bound.env().isEmpty());
        }
    }

    @Test
    void rejectsWhatCannotBeBound() throws Exception {
        add(token("api-token", TOKEN));
        add(login("registry", "alice", PASSWORD));
        add(file("openstack", "clouds.yaml", "region: north"));
        add(new OtherCredentials("other"));

        AbortException e =
                assertThrows(AbortException.class, () -> BoundCredentials.bind(bindings("X", "other"), null));
        assertThat(e.getMessage(), containsString("Credential other is of the type Some other kind"));
        assertThat(e.getMessage(), containsString("SSH username with private key"));

        // The second and third variable of one credential can be the first of another.
        e = assertThrows(
                AbortException.class,
                () -> BoundCredentials.bind(bindings("X", "registry", "X_PSW", "api-token"), null));
        assertThat(e.getMessage(), containsString("More than one credential sets the variable X_PSW"));
        e = assertThrows(
                AbortException.class,
                () -> BoundCredentials.bind(bindings("x_usr", "api-token", "X", "registry"), null));
        assertThat(e.getMessage(), containsString("More than one credential sets the variable X_USR"));

        // The exception that Java throws for such a value quotes it.
        add(token("binary", "t0ken\0binary"));
        e = assertThrows(AbortException.class, () -> BoundCredentials.bind(bindings("X", "binary"), null));
        assertThat(e.getMessage(), containsString("X"));
        assertThat(e.getMessage(), not(containsString("t0ken")));

        // Files that were written before the failure are not left behind.
        assertThrows(
                AbortException.class, () -> BoundCredentials.bind(bindings("F", "openstack", "X", "absent"), null));
        assertThat(credentialDirectories(), empty());
    }

    /** Jenkins does this when it starts, for the files of commands that were running when it was last stopped. */
    @Test
    void leftoverFilesAreDeletedWhenJenkinsStarts() throws Exception {
        Path root = AgentStateDirectory.get().root().toPath();
        Files.createDirectories(root);
        Path stale = Files.createDirectory(root.resolve(".credentials-left-behind"));
        Files.writeString(Files.createDirectory(stale.resolve("KEY")).resolve("key"), KEY);
        Path other = Files.createDirectory(root.resolve(".something-else"));
        File agentDirectory = TestUtil.createRecord("local-aaaaa", "test", template);

        BoundCredentials.deleteLeftovers(root.toFile());

        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(other));
        assertTrue(agentDirectory.isDirectory());
        assertThat(credentialDirectories(), contains(".something-else"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Needs printf and base64")
    void masksSecretsInTheFormsThatCommandsPrintThem(@TempDir File dir) throws Exception {
        String accented = "zażółć-gęślą-jaźń";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int exitCode = CommandRunner.run(
                "echo \"plain $A and $B.\"\n"
                        + "printf 'encoded %s\\n' \"$(printf %s \"$A\" | base64)\"\n"
                        + "echo \"other text: żółw\"\n",
                new EnvVars("A", TOKEN, "B", accented),
                dir,
                30,
                new StreamTaskListener(output, StandardCharsets.UTF_8),
                BoundCredentials.pattern(List.of(TOKEN, accented, "")),
                () -> false);
        assertEquals(0, exitCode);
        String text = output.toString(StandardCharsets.UTF_8);
        assertThat(text, containsString("plain **** and ****."));
        assertThat(text, containsString("encoded ****"));
        assertThat("what is not a secret is passed on as it was", text, containsString("other text: żółw"));
        assertNull(BoundCredentials.pattern(List.of()));
        assertNull(BoundCredentials.pattern(List.of("")));
    }

    @Test
    void validatesForm() throws Exception {
        add(token("api-token", TOKEN));
        add(key("hypervisor", "root", null));
        add(new OtherCredentials("other"));
        CredentialBinding.DescriptorImpl descriptor =
                r.jenkins.getDescriptorByType(CredentialBinding.DescriptorImpl.class);
        assertThat(descriptor.doCheckVariable("TOKEN"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckVariable("_t0ken"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckVariable(""), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckVariable("0TOKEN"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckVariable("MY-TOKEN"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckVariable("JENKINS_URL"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckCredentialsId("api-token"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckCredentialsId("hypervisor"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckCredentialsId(""), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckCredentialsId("absent"), hasKind(FormValidation.Kind.WARNING));
        assertThat(descriptor.doCheckCredentialsId("other"), hasKind(FormValidation.Kind.ERROR));

        // Those that can be bound, with the ones that are kept from jobs.
        assertThat(
                descriptor.doFillCredentialsIdItems("absent").stream()
                        .map(option -> option.value)
                        .toList(),
                containsInAnyOrder("", "api-token", "hypervisor", "absent"));
    }

    @Test
    void onlyAdministratorsSeeCredentials() throws Exception {
        add(token("api-token", TOKEN));
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Jenkins.MANAGE, Jenkins.SYSTEM_READ, Computer.CONFIGURE, CredentialsProvider.VIEW)
                .everywhere()
                .to("manager"));
        String url = "descriptorByName/" + CredentialBinding.class.getName();
        try (JenkinsRule.WebClient wc = r.createWebClient().login("manager")) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            var response = TestUtil.postForResponse(wc, url + "/fillCredentialsIdItems?credentialsId=api-token");
            assertEquals(200, response.getStatusCode());
            assertThat(response.getContentAsString(), containsString("api-token"));
            assertThat("only what is selected already", response.getContentAsString(), not(containsString("\"\"")));
            assertEquals(403, TestUtil.post(wc, url + "/checkCredentialsId?value=api-token"));
            assertEquals(403, TestUtil.post(wc, url + "/checkVariable?value=TOKEN"));
        }
        try (var ignored = hudson.security.ACL.as2(
                hudson.model.User.getOrCreateByIdOrFullName("manager").impersonate2())) {
            ListBoxModel options = r.jenkins
                    .getDescriptorByType(CredentialBinding.DescriptorImpl.class)
                    .doFillCredentialsIdItems("api-token");
            assertEquals(
                    List.of("api-token"),
                    options.stream().map(option -> option.value).toList());
            assertThat(options.get(0).name, not(containsString("Secret text")));
        }
    }

    /** A credential of a type that the plugin knows nothing about. */
    public static class OtherCredentials extends BaseStandardCredentials {

        private static final long serialVersionUID = 1L;

        OtherCredentials(String id) {
            super(CredentialsScope.GLOBAL, id, null);
        }

        @TestExtension
        public static class DescriptorImpl extends BaseStandardCredentialsDescriptor {
            @Override
            public String getDisplayName() {
                return "Some other kind";
            }
        }
    }

    /** A secret text that cannot be read at the moment. */
    public static class UnavailableCredentials extends BaseStandardCredentials implements StringCredentials {

        private static final long serialVersionUID = 1L;

        UnavailableCredentials(String id) {
            super(CredentialsScope.GLOBAL, id, null);
        }

        @Override
        public Secret getSecret() {
            throw new CredentialsUnavailableException("secret", "The store is out of reach");
        }

        @TestExtension
        public static class DescriptorImpl extends BaseStandardCredentialsDescriptor {
            @Override
            public String getDisplayName() {
                return "Remote secret text";
            }
        }
    }
}
