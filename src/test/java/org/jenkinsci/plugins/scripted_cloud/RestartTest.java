package org.jenkinsci.plugins.scripted_cloud;

import static jenkins.test.RunMatchers.completed;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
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
import hudson.slaves.NodeProvisioner;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.plaincredentials.impl.FileCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** What becomes of agents when the controller restarts, with agents that are processes on this machine. */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "The commands are shell scripts")
class RestartTest {

    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @AutoClose
    private final LogRecorder logs =
            new LogRecorder().recordPackage(ScriptedCloud.class, Level.FINE).record(NodeProvisioner.class, Level.FINE);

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

    @Test
    void launchedAgentIsNotProvisionedAgain() throws Throwable {
        AtomicReference<String> agent = new AtomicReference<>();
        sessions.then(r -> {
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setProvisionCommand(agents.reconnectingProvisionCommand());
            ScriptedCloud cloud = TestUtil.addCloud(r, "test", template);
            TestUtil.configure(r.createFreeStyleProject("p"), "local", "true");
            agent.set(TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template));
        });
        sessions.then(r -> {
            ScriptedCloudAgent node = TestUtil.agent(r, agent.get());
            assertNotNull(node, "the agent is still a node");
            assertTrue(node.isLaunched());
            // Its process reconnects by itself.
            Computer computer = node.toComputer();
            await().atMost(Duration.ofMinutes(2)).until(computer::isOnline);

            // It runs one build, like any other agent, and is then destroyed.
            assertTrue(node.isAcceptingTasks());
            FreeStyleBuild build = r.buildAndAssertSuccess(r.jenkins.getItemByFullName("p", FreeStyleProject.class));
            assertEquals(agent.get(), build.getBuiltOnStr());
            assertThat(agents.provisioned(), contains(agent.get()));
            await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, contains(agent.get()));
        });
    }

    /** Nobody is left to wait for an agent whose provision command was running; what it made so far is destroyed. */
    @Test
    void agentThatWasBeingProvisionedIsDestroyed() throws Throwable {
        Path first = agents.file("first");
        Path pid = agents.file("provision-pid");
        sessions.then(r -> {
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setProvisionCommand(agents.recordProvision()
                    + LocalAgents.once(
                            first, "echo half > half-made\n" + LocalAgents.writePid(pid) + "exec sleep 600\n")
                    + agents.startAgent());
            TestUtil.addCloud(r, "test", template);
            FreeStyleProject project = TestUtil.configure(r.createFreeStyleProject("p"), "local", "true");
            project.scheduleBuild2(0);
            await().atMost(Duration.ofSeconds(60))
                    .until(() -> agents.provisioned().size() == 1 && Files.exists(pid) && Files.size(pid) > 0);
            String agent = agents.provisioned().get(0);
            assertTrue(new File(AgentStateDirectory.get().directory(agent), "half-made").isFile());
            assertNotNull(r.jenkins.getNode(agent));
            // The thread that waits for the command would carry on in this process. CrashTest has a Jenkins of its own
            // killed, which the command survives.
            TestUtil.stopLaunches(r);
            assertNotNull(r.jenkins.getNode(agent));
        });
        sessions.then(r -> {
            String agent = agents.provisioned().get(0);
            TestUtil.awaitNodeRemoved(r, agent);
            TestUtil.awaitDestroyed(agent);
            assertEquals(agent, agents.destroyed().get(0));

            // The build still waits in the queue, and gets a new agent.
            FreeStyleProject project = r.jenkins.getItemByFullName("p", FreeStyleProject.class);
            await().atMost(Duration.ofMinutes(3)).until(() -> project.getBuildByNumber(1), completed());
            FreeStyleBuild build = r.assertBuildStatusSuccess(project.getBuildByNumber(1));
            assertThat(agents.provisioned(), contains(agent, build.getBuiltOnStr()));
            await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, hasSize(2));
            assertThat(agents.destroyed(), contains(agent, build.getBuiltOnStr()));
        });
    }

    /** Its node is gone already, and its record has the destroy command run again. */
    @Test
    void agentThatWasBeingDestroyedIsDestroyedAfterRestart() throws Throwable {
        Path pid = agents.file("destroy-pid");
        AtomicReference<String> agent = new AtomicReference<>();
        sessions.then(r -> {
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setProvisionCommand(agents.reconnectingProvisionCommand());
            template.setDestroyCommand(LocalAgents.unlessExists(pid, LocalAgents.writePid(pid) + "exec sleep 600\n")
                    + agents.destroyCommand());
            TestUtil.addCloud(r, "test", template);
            FreeStyleProject project = TestUtil.configure(r.createFreeStyleProject("p"), "local", "true");
            agent.set(r.buildAndAssertSuccess(project).getBuiltOnStr());
            await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(pid) && Files.size(pid) > 0);
        });
        ProcessHandle.of(TestUtil.readPid(pid)).ifPresent(ProcessHandle::destroyForcibly);
        sessions.then(r -> {
            assertNull(r.jenkins.getNode(agent.get()));
            assertTrue(TestUtil.hasRecord(agent.get()));
            // The command that was killed may not have been seen to end yet.
            await().atMost(Duration.ofSeconds(60)).until(() -> {
                TestUtil.collectGarbage();
                return !TestUtil.hasRecord(agent.get());
            });
            assertThat(agents.destroyed(), contains(agent.get()));
        });
    }

    /**
     * Nothing waits for a destroy command when Jenkins stops, so the files of its credentials are left behind. They
     * are deleted as soon as Jenkins is back.
     */
    @Test
    void credentialFilesLeftByDestroyCommandAreDeletedWhenJenkinsStartsAgain() throws Throwable {
        Path pid = agents.file("destroy-pid");
        AtomicReference<Path> file = new AtomicReference<>();
        sessions.then(r -> {
            SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(new FileCredentialsImpl(
                            CredentialsScope.SYSTEM,
                            "clouds",
                            null,
                            "clouds.yaml",
                            SecretBytes.fromBytes("password: s3cr3t".getBytes(StandardCharsets.UTF_8))));
            SystemCredentialsProvider.getInstance().save();
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setCredentials(TestUtil.bindings("CLOUDS", "clouds"));
            template.setDestroyCommand(LocalAgents.unlessExists(
                            pid,
                            "echo \"$CLOUDS\" > " + LocalAgents.quote(agents.file("path")) + "\n"
                                    + LocalAgents.writePid(pid)
                                    + "exec sleep 600\n")
                    + "test -f \"$CLOUDS\"\n"
                    + agents.destroyCommand());
            TestUtil.addCloud(r, "test", template);
            TestUtil.createRecord("local-aaaaa", "test", template);
            ExtensionList.lookupSingleton(GarbageCollection.class).doRun();
            await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(pid) && Files.size(pid) > 0);
            file.set(Path.of(Files.readString(agents.file("path")).trim()));
            assertTrue(Files.exists(file.get()));
        });
        sessions.then(r -> {
            assertFalse(Files.exists(file.get()));
            assertFalse(Files.exists(file.get().getParent().getParent()));
            // The command would have died with a real Jenkins process, or would be an orphan by now.
            ProcessHandle.of(TestUtil.readPid(pid)).ifPresent(ProcessHandle::destroyForcibly);
            TestUtil.collectGarbage();
            assertThat(agents.destroyed(), contains("local-aaaaa"));
            assertFalse(TestUtil.hasRecord("local-aaaaa"));
        });
    }

    /** What an administrator is told about a destroy command that fails outlasts the Jenkins process. */
    @Test
    void failureToDestroyIsStillShownAfterRestart() throws Throwable {
        AtomicReference<String> agent = new AtomicReference<>();
        sessions.then(r -> {
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setDestroyCommand("echo the volume is still attached\nexit 7");
            TestUtil.addCloud(r, "test", template);
            FreeStyleProject project = TestUtil.configure(r.createFreeStyleProject("p"), "local", "true");
            agent.set(r.buildAndAssertSuccess(project).getBuiltOnStr());
            TestUtil.awaitNodeRemoved(r, agent.get());
            TestUtil.awaitDestroyFailed(agent.get());
        });
        sessions.then(r -> {
            List<OrphanedInstances.Row> rows =
                    ExtensionList.lookupSingleton(OrphanedInstances.class).getRows();
            assertThat(rows, hasSize(1));
            OrphanedInstances.Row row = rows.get(0);
            assertEquals(agent.get(), row.getName());
            assertEquals("test", row.getCloud());
            assertEquals("local", row.getTemplate());
            assertThat(row.getFailure(), containsString("exited with code 7"));
        });
    }

    /** An agent is kept for a Pipeline build that is in the middle of using it. */
    @Test
    void pipelineBuildContinuesOnItsAgent() throws Throwable {
        sessions.then(r -> {
            ScriptedCloudAgentTemplate template = agents.template("local", "local");
            template.setProvisionCommand(agents.reconnectingProvisionCommand());
            TestUtil.addCloud(r, "test", template);
            WorkflowJob project = r.createProject(WorkflowJob.class, "p");
            project.setDefinition(new CpsFlowDefinition(
                    "node('local') {\n  sh 'echo before on $NODE_NAME'\n  semaphore 'wait'\n  sh 'echo after on $NODE_NAME'\n}",
                    true));
            WorkflowRun build = project.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", build);
        });
        sessions.then(r -> {
            WorkflowRun build =
                    r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            assertThat(agents.provisioned(), hasSize(1));
            String agent = agents.provisioned().get(0);
            assertEquals(
                    TestUtil.activity(agent).getId(), TestUtil.agent(r, agent).getId());
            SemaphoreStep.success("wait/1", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(build));
            r.assertLogContains("before on " + agent, build);
            r.assertLogContains("after on " + agent, build);
            assertThat(agents.provisioned(), contains(agent));
            await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, contains(agent));
            TestUtil.awaitNoAgents(r);
            assertEquals(
                    ProvisioningActivity.Status.OK,
                    TestUtil.awaitCompletedActivity(agent).getStatus());
        });
    }
}
