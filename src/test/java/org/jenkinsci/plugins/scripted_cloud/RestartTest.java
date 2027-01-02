package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.ExtensionList;
import hudson.model.Computer;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Node;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.plaincredentials.impl.FileCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/**
 * What becomes of agents when the controller restarts, with agents that are processes on this machine.
 *
 * <p>Jenkins runs as a process of its own, so a restart closes the connections of agents and leaves commands running, as
 * it does in production. The steps that run in that process can only use what is public in the plugin.
 */
class RestartTest {

    @RegisterExtension
    private final RealJenkinsExtension jenkins = new RealJenkinsExtension()
            .withPackageLogger(ScriptedCloud.class, Level.FINE)
            .withLogger(NodeProvisioner.class, Level.FINE)
            // As in the POM, which only sets them for the process of the tests.
            .javaOptions(
                    "-Dhudson.model.LoadStatistics.clock=1000", "-Dhudson.slaves.NodeProvisioner.initialDelay=1000");

    @TempDir
    private Path tmp;

    private LocalAgents agents;

    @BeforeEach
    void beforeEach() {
        agents = new LocalAgents(tmp);
    }

    @AfterEach
    void afterEach() {
        agents.close();
    }

    /** Adds a cloud whose agents have the label {@code local}. */
    private static ScriptedCloud addCloud(
            JenkinsRule r, String remoteFS, String provisionCommand, String destroyCommand) throws Exception {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("local");
        template.setLabelString("local");
        template.setRemoteFS(remoteFS);
        template.setProvisionCommand(provisionCommand);
        template.setDestroyCommand(destroyCommand);
        return TestUtil.addCloud(r, "test", template);
    }

    /** Provisions an agent that no build asked for, and waits until its launch is over. */
    private static ScriptedCloudAgent addIdleAgent(JenkinsRule r, ScriptedCloud cloud) throws Exception {
        Node agent = cloud.provision(new Cloud.CloudState(Label.get("local"), 0), 1)
                .iterator()
                .next()
                .future
                .get();
        r.jenkins.addNode(agent);
        Computer computer = agent.toComputer();
        assertNotNull(computer);
        // Printed when the agent has been saved as one that reconnects by itself.
        await().atMost(Duration.ofMinutes(2)).until(computer::getLog, containsString("The agent has connected"));
        return (ScriptedCloudAgent) agent;
    }

    /** The path that tests pass to {@link #addCloud}. */
    private String remoteFS() {
        return agents.file("fs").toString();
    }

    private File stateDirectory(String agent) {
        return new File(jenkins.getHome(), "scripted-cloud/" + agent);
    }

    private static void awaitFile(File file) {
        await().atMost(Duration.ofMinutes(2)).until(file::exists);
    }

    private static void collectGarbage() {
        ExtensionList.lookupSingleton(GarbageCollection.class).doRun();
    }

    /** What is left of agents whose node is gone, until their destroy command has succeeded. */
    private static List<OrphanedInstances.Row> orphans() {
        return ExtensionList.lookupSingleton(OrphanedInstances.class).getRows();
    }

    /** Waits until the node of an agent is gone and the destroy command has succeeded for every agent without one. */
    private static void awaitDestroyed(JenkinsRule r, String agent) {
        TestUtil.awaitNodeRemoved(r, agent);
        await().atMost(Duration.ofMinutes(2)).until(RestartTest::orphans, empty());
    }

    @Test
    void launchedAgentIsNotProvisionedAgain() throws Throwable {
        String remoteFS = remoteFS();
        String provisionCommand = agents.reconnectingProvisionCommand();
        String destroyCommand = agents.destroyCommand();
        String agent = jenkins.then(r -> {
            ScriptedCloud cloud = addCloud(r, remoteFS, provisionCommand, destroyCommand);
            TestUtil.configure(r.createFreeStyleProject("p"), "local");
            return addIdleAgent(r, cloud).getNodeName();
        });
        jenkins.then(r -> {
            ScriptedCloudAgent node = TestUtil.agent(r, agent);
            assertNotNull(node, "the agent is still a node");
            assertTrue(node.isLaunched());
            // Its process reconnects by itself.
            Computer computer = node.toComputer();
            await().atMost(Duration.ofMinutes(2)).until(computer::isOnline);

            // It runs one build, like any other agent, and is then destroyed.
            assertTrue(node.isAcceptingTasks());
            FreeStyleBuild build = r.buildAndAssertSuccess(r.jenkins.getItemByFullName("p", FreeStyleProject.class));
            assertEquals(agent, build.getBuiltOnStr());
            awaitDestroyed(r, agent);
        });
        assertThat(agents.provisioned(), contains(agent));
        assertThat(agents.destroyed(), contains(agent));
    }

    /** Nobody is left to wait for an agent whose provision command was running; what it made so far is destroyed. */
    @Test
    void agentThatWasBeingProvisionedIsDestroyed() throws Throwable {
        Path first = agents.file("first");
        File halfWay = agents.file("half-way").toFile();
        String remoteFS = remoteFS();
        String provisionCommand = agents.recordProvision()
                + Script.once(
                        first, Script.touch(Path.of("half-made")) + Script.touch(halfWay.toPath()) + Script.sleep(600))
                + agents.startAgent();
        String destroyCommand = agents.destroyCommand();
        jenkins.then(r -> {
            addCloud(r, remoteFS, provisionCommand, destroyCommand);
            TestUtil.configure(r.createFreeStyleProject("p"), "local").scheduleBuild2(0);
            awaitFile(halfWay);
        });
        String agent = agents.provisioned().get(0);
        assertTrue(new File(stateDirectory(agent), "half-made").isFile());

        // The build still waits in the queue, and gets a new agent.
        String second = jenkins.then(r -> {
            TestUtil.awaitNodeRemoved(r, agent);
            FreeStyleProject project = r.jenkins.getItemByFullName("p", FreeStyleProject.class);
            FreeStyleBuild build =
                    await().atMost(Duration.ofMinutes(3)).until(() -> project.getBuildByNumber(1), notNullValue());
            r.assertBuildStatusSuccess(r.waitForCompletion(build));
            awaitDestroyed(r, build.getBuiltOnStr());
            return build.getBuiltOnStr();
        });
        assertThat(agents.provisioned(), contains(agent, second));
        assertThat(agents.destroyed(), contains(agent, second));
        assertFalse(stateDirectory(agent).exists());
    }

    /** Its node is gone already, and its record has the destroy command run again. */
    @Test
    void agentThatWasBeingDestroyedIsDestroyedAfterRestart() throws Throwable {
        File started = agents.file("destroy-started").toFile();
        Path release = agents.file("release");
        String remoteFS = remoteFS();
        String provisionCommand = agents.provisionCommand();
        String destroyCommand =
                Script.once(started.toPath(), Script.waitFor(release) + "exit 1\n") + agents.destroyCommand();
        String agent = jenkins.then(r -> {
            addCloud(r, remoteFS, provisionCommand, destroyCommand);
            FreeStyleProject project = TestUtil.configure(r.createFreeStyleProject("p"), "local");
            String builtOn = r.buildAndAssertSuccess(project).getBuiltOnStr();
            awaitFile(started);
            return builtOn;
        });
        // Jenkins does not wait for the command when it stops, so the command is still running.
        Files.createFile(release);

        jenkins.then(r -> {
            assertNull(r.jenkins.getNode(agent));
            assertThat(orphans(), hasSize(1));
            collectGarbage();
            awaitDestroyed(r, agent);
        });
        assertThat(agents.destroyed(), contains(agent));
    }

    /**
     * Nothing waits for a destroy command when Jenkins stops, so the files of its credentials are left behind. They
     * are deleted as soon as Jenkins is back.
     */
    @Test
    void credentialFilesLeftByDestroyCommandAreDeletedWhenJenkinsStartsAgain() throws Throwable {
        Path path = agents.file("path");
        Path release = agents.file("release");
        Path ended = agents.file("ended");
        String remoteFS = remoteFS();
        String provisionCommand = agents.provisionCommand();
        String destroyCommand = Script.unlessExists(
                        path,
                        Script.append("$CLOUDS", path) + Script.waitFor(release) + Script.touch(ended) + "exit 1\n")
                + Script.of("test -f \"$CLOUDS\"\n", "@if not exist \"%CLOUDS%\" exit 1\n")
                + agents.destroyCommand();
        File pathFile = path.toFile();
        String agent = jenkins.then(r -> {
            SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(new FileCredentialsImpl(
                            CredentialsScope.SYSTEM,
                            "clouds",
                            null,
                            "clouds.yaml",
                            SecretBytes.fromBytes("password: s3cr3t".getBytes(StandardCharsets.UTF_8))));
            SystemCredentialsProvider.getInstance().save();
            ScriptedCloud cloud = addCloud(r, remoteFS, provisionCommand, destroyCommand);
            cloud.getTemplates().get(0).setCredentials(TestUtil.bindings("CLOUDS", "clouds"));
            r.jenkins.save();
            ScriptedCloudAgent node = addIdleAgent(r, cloud);
            node.terminate();
            await().atMost(Duration.ofMinutes(1)).until(() -> pathFile.length() > 0);
            return node.getNodeName();
        });
        Path file = Path.of(Files.readString(path).trim());
        assertTrue(Files.exists(file));

        jenkins.startJenkins();
        assertFalse(Files.exists(file));
        assertFalse(Files.exists(file.getParent().getParent()));

        Files.createFile(release);
        await().atMost(Duration.ofMinutes(1)).until(() -> Files.exists(ended));
        jenkins.runRemotely(r -> {
            collectGarbage();
            awaitDestroyed(r, agent);
        });
        assertThat(agents.destroyed(), contains(agent));
    }

    /** What an administrator is told about a destroy command that fails outlasts the Jenkins process. */
    @Test
    void failureToDestroyIsStillShownAfterRestart() throws Throwable {
        String remoteFS = remoteFS();
        String provisionCommand = agents.provisionCommand();
        String agent = jenkins.then(r -> {
            addCloud(r, remoteFS, provisionCommand, "echo the volume is still attached\nexit 7");
            FreeStyleProject project = TestUtil.configure(r.createFreeStyleProject("p"), "local");
            String builtOn = r.buildAndAssertSuccess(project).getBuiltOnStr();
            TestUtil.awaitNodeRemoved(r, builtOn);
            await().atMost(Duration.ofMinutes(1))
                    .until(() -> orphans().stream().anyMatch(row -> row.getFailure() != null));
            return builtOn;
        });
        jenkins.then(r -> {
            List<OrphanedInstances.Row> rows = orphans();
            assertThat(rows, hasSize(1));
            OrphanedInstances.Row row = rows.get(0);
            assertEquals(agent, row.getName());
            assertEquals("test", row.getCloud());
            assertEquals("local", row.getTemplate());
            assertThat(row.getFailure(), containsString("exited with code 7"));
        });
    }

    /** A Pipeline step that runs a script on the agent. */
    private static String step(String script) {
        return Script.of("sh", "bat") + " '''" + script.replace("\\", "\\\\") + "'''\n";
    }

    /** An agent is kept for a Pipeline build that is in the middle of using it. */
    @Test
    void pipelineBuildContinuesOnItsAgent() throws Throwable {
        File release = agents.file("release").toFile();
        String remoteFS = remoteFS();
        String provisionCommand = agents.reconnectingProvisionCommand();
        String destroyCommand = agents.destroyCommand();
        String pipeline = "node('local') {\n"
                + step(Script.echo("before on $NODE_NAME") + Script.waitFor(release.toPath()))
                + step(Script.echo("after on $NODE_NAME"))
                + "}";
        jenkins.then(r -> {
            addCloud(r, remoteFS, provisionCommand, destroyCommand);
            WorkflowJob project = r.createProject(WorkflowJob.class, "p");
            project.setDefinition(new CpsFlowDefinition(pipeline, true));
            r.waitForMessage("before on local-", project.scheduleBuild2(0).waitForStart());
        });
        assertThat(agents.provisioned(), hasSize(1));
        String agent = agents.provisioned().get(0);
        jenkins.then(r -> {
            WorkflowRun build =
                    r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            assertEquals(
                    TestUtil.activity(agent).getId(), TestUtil.agent(r, agent).getId());
            Files.createFile(release.toPath());
            r.assertBuildStatusSuccess(r.waitForCompletion(build));
            r.assertLogContains("before on " + agent, build);
            r.assertLogContains("after on " + agent, build);
            awaitDestroyed(r, agent);
            assertEquals(
                    ProvisioningActivity.Status.OK,
                    TestUtil.awaitCompletedActivity(agent).getStatus());
        });
        assertThat(agents.provisioned(), contains(agent));
        assertThat(agents.destroyed(), contains(agent));
    }
}
