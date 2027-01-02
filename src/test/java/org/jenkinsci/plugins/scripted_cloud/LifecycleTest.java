package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.ExtensionList;
import hudson.cli.CLICommandInvoker;
import hudson.model.Computer;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.queue.QueueTaskFuture;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.SlaveComputer;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.cloudstats.PhaseExecution;
import org.jenkinsci.plugins.cloudstats.PhaseExecutionAttachment;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.durabletask.executors.OnceRetentionStrategy;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Runs builds on agents that the cloud provisions through the node provisioner, where "provisioning" starts an agent
 * process on this machine; see {@link LocalAgents}.
 */
@WithJenkins
class LifecycleTest extends AbstractLocalAgentsTest {

    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @AutoClose
    private final LogRecorder logs = new LogRecorder()
            .recordPackage(ScriptedCloud.class, Level.FINE)
            .record(NodeProvisioner.class, Level.FINE)
            .capture(1000);

    /**
     * Looked up each time: Jenkins drops a label that neither a node nor a cloud has, and makes another object for it
     * later. A provisioner reached through the old object would not see the nodes of the label.
     */
    private static Label label() {
        return Label.get("local");
    }

    private FreeStyleProject project() throws Exception {
        return TestUtil.configure(r.createFreeStyleProject(), "local");
    }

    private FreeStyleProject project(String script) throws Exception {
        return TestUtil.configure(r.createFreeStyleProject(), "local", script);
    }

    @Test
    void buildRunsOnAgentThatIsThenDestroyed() throws Exception {
        FreeStyleBuild build = r.buildAndAssertSuccess(project(Script.echo("built on $NODE_NAME")));

        String agent = build.getBuiltOnStr();
        assertThat(agent, matchesPattern("local-[bcdfghjklmnpqrstvwxz0-9]{5}"));
        r.assertLogContains("built on " + agent, build);
        TestUtil.awaitNoAgents(r);
        assertThat(agents.provisioned(), contains(agent));
        assertThat(agents.destroyed(), contains(agent));
        assertFalse(TestUtil.hasRecord(agent));
        assertThat(TestUtil.recordNames(), empty());
        ProvisioningActivity activity = TestUtil.awaitCompletedActivity(agent);
        for (ProvisioningActivity.Phase phase : ProvisioningActivity.Phase.values()) {
            assertNotNull(activity.getPhaseExecution(phase), () -> "went through " + phase);
        }
        assertEquals(ProvisioningActivity.Status.OK, activity.getStatus());
    }

    /** What the README promises to the commands. */
    @Test
    void commandsGetTheirVariablesAndShareAWorkingDirectory() throws Exception {
        Path provisionEnv = agents.file("provision-env");
        Path destroyEnv = agents.file("destroy-env");
        template.setLabelString("local extra");
        template.setProvisionCommand(dumpEnvironment(provisionEnv)
                + Script.echo("the secret is $JENKINS_SECRET")
                + Script.append("i-0123", Path.of("instance-id"))
                + agents.provisionCommand());
        template.setDestroyCommand(dumpEnvironment(destroyEnv)
                + Script.of("cat", "@type") + " instance-id > " + Script.quote(agents.file("destroyed-instance")) + "\n"
                + agents.destroyCommand());

        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        Computer computer = r.jenkins.getComputer(agent);
        assertNotNull(computer);
        String secret = ((ScriptedCloudComputer) computer).getJnlpMac();
        String fs = template.getRemoteFS();
        assertEquals(
                List.of(
                        "JENKINS_AGENT_LABELS=local extra",
                        "JENKINS_AGENT_NAME=" + agent,
                        "JENKINS_AGENT_WORKDIR=" + fs,
                        "JENKINS_CLOUD_NAME=test",
                        "JENKINS_SECRET=" + secret,
                        "JENKINS_TEMPLATE_NAME=local",
                        "JENKINS_URL=" + r.getURL()),
                ownVariables(provisionEnv));
        // The agent is ready a moment before the output of the command is back in its log.
        await().atMost(Duration.ofSeconds(10)).until(computer::getLog, containsString("the secret is ****"));
        assertThat(computer.getLog(), not(containsString(secret)));
        File stateDirectory = AgentStateDirectory.get().directory(agent);
        assertTrue(new File(stateDirectory, "instance-id").isFile());
        if (AgentStateDirectory.POSIX) {
            assertEquals(
                    PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(stateDirectory.toPath()),
                    "commands may leave secrets there");
        }

        // Garbage collection leaves a live agent alone.
        TestUtil.collectGarbage();
        assertThat(agents.destroyed(), empty());

        TestUtil.agent(r, agent).terminate();
        assertNull(r.jenkins.getNode(agent));
        TestUtil.awaitDestroyed(agent);
        assertEquals(
                List.of(
                        "JENKINS_AGENT_LABELS=local extra",
                        "JENKINS_AGENT_NAME=" + agent,
                        "JENKINS_AGENT_WORKDIR=" + fs,
                        "JENKINS_CLOUD_NAME=test",
                        "JENKINS_TEMPLATE_NAME=local",
                        "JENKINS_URL=" + r.getURL()),
                ownVariables(destroyEnv));
        assertEquals(
                "i-0123", Files.readString(agents.file("destroyed-instance")).trim());
        assertFalse(stateDirectory.exists());
    }

    private static String dumpEnvironment(Path to) {
        return Script.of("env", "@set") + " > " + Script.quote(to) + "\n";
    }

    /** The variables in such a dump that this plugin sets, in alphabetical order. */
    private static List<String> ownVariables(Path dump) throws IOException {
        Pattern own = Pattern.compile(
                "JENKINS_(URL|SECRET|AGENT_NAME|AGENT_WORKDIR|AGENT_LABELS|CLOUD_NAME|TEMPLATE_NAME)=.*");
        return Files.readAllLines(dump).stream()
                .filter(own.asMatchPredicate())
                .sorted()
                .toList();
    }

    /** As many agents as builds, however often the provisioner asks again. */
    @Test
    void provisionsExactlyOneAgentPerBuild() throws Exception {
        // Slow enough for the provisioner to run several more times while the agents come up.
        template.setProvisionCommand(Script.sleep(4) + agents.provisionCommand());
        int builds = 3;

        List<QueueTaskFuture<FreeStyleBuild>> futures = new ArrayList<>();
        for (int i = 0; i < builds; i++) {
            futures.add(project(Script.sleep(2)).scheduleBuild2(0));
        }
        List<String> builtOn = new ArrayList<>();
        for (QueueTaskFuture<FreeStyleBuild> future : futures) {
            builtOn.add(
                    r.assertBuildStatusSuccess(future.get(5, TimeUnit.MINUTES)).getBuiltOnStr());
        }

        TestUtil.awaitNoAgents(r);
        // Long enough for the provisioner to act on demand it might still wrongly see.
        Thread.sleep(5000);
        assertThat(agents.provisioned(), containsInAnyOrder(builtOn.toArray()));
        await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, containsInAnyOrder(builtOn.toArray()));
        assertThat(TestUtil.agentNames(r), empty());
        assertThat(TestUtil.recordNames(), empty());
    }

    /** Such a build is still in the queue, while the agent that it is given is no longer free. */
    @Test
    void buildThatIsAboutToStartNeedsNoAgent() throws Exception {
        // Nothing is provisioned while the build waits for the agent that is already there.
        cloud.setInstanceCap(0);
        SlaveComputer computer = (SlaveComputer) r.createOnlineSlave(label()).toComputer();
        computer.setAcceptingTasks(false);
        TestUtil.queue(r, label(), 1);

        // The executor needs the lock to begin with the build.
        Queue.withLock(() -> {
            computer.setAcceptingTasks(true);
            r.jenkins.getQueue().maintain();
            assertThat(r.jenkins.getQueue().getPendingItems(), hasSize(1));
            cloud.setInstanceCap(ScriptedCloud.DEFAULT_INSTANCE_CAP);
            long before = reviews();
            label().nodeProvisioner.suggestReviewNow();
            await().atMost(Duration.ofSeconds(30)).until(() -> reviews() > before);
            assertThat(InFlightAgents.get().agents().keySet(), empty());
        });
        r.waitUntilNoActivity();
        assertThat(agents.provisioned(), empty());
    }

    /** Jenkins does not start them, and an agent from before a restart gets no build after it. */
    @Test
    void nothingIsProvisionedForBuildsHeldBackByShutdown() throws Exception {
        r.jenkins.doQuietDown();
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(30)).until(() -> r.jenkins.getQueue().getBuildableItems(), hasSize(1));

        letProvisionerReview(3);
        assertThat(InFlightAgents.get().agents().keySet(), empty());

        r.jenkins.doCancelQuietDown();
        r.assertBuildStatusSuccess(future.get(2, TimeUnit.MINUTES));
        assertThat(agents.provisioned(), hasSize(1));
    }

    /** Gives the provisioner the time to look at the builds that wait this many times, which it does once a second. */
    private static void letProvisionerReview(int times) throws InterruptedException {
        for (int i = 0; i < times; i++) {
            label().nodeProvisioner.suggestReviewNow();
            Thread.sleep(1000);
        }
    }

    /** How many times the strategy of this plugin has looked at builds that wait. */
    private long reviews() {
        return logs.getRecords().stream()
                .filter(record -> record.getLoggerName().equals(NoDelayProvisionerStrategy.class.getName())
                        && record.getMessage().startsWith("Available capacity="))
                .count();
    }

    private static <T> void removeExtension(Class<T> type, Class<? extends T> implementation) {
        ExtensionList<T> extensions = ExtensionList.lookup(type);
        assertTrue(extensions.remove(extensions.get(implementation)));
    }

    /** At once, rather than when an agent of the first cloud is gone or the standard strategy steps in. */
    @Test
    void secondCloudIsAskedForWhatFirstHasNoRoomFor() throws Exception {
        removeExtension(NodeProvisioner.Strategy.class, NodeProvisioner.StandardStrategyImpl.class);
        cloud.setInstanceCap(1);
        TestUtil.addCloud(r, "second", agents.template("second", "local"));
        Path release = agents.file("release");
        String script = Script.waitFor(release);

        QueueTaskFuture<FreeStyleBuild> one = project(script).scheduleBuild2(0);
        QueueTaskFuture<FreeStyleBuild> two = project(script).scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, hasSize(2));
        Files.createFile(release);

        r.assertBuildStatusSuccess(one.get(2, TimeUnit.MINUTES));
        r.assertBuildStatusSuccess(two.get(2, TimeUnit.MINUTES));
        assertThat(agents.provisioned(), containsInAnyOrder(startsWith("local-"), startsWith("second-")));
    }

    @Test
    void neverHasMoreAgentsThanCap() throws Throwable {
        cloud.setInstanceCap(2);
        int builds = 5;
        int peak = TestUtil.peakDuring(() -> TestUtil.agents(r).size(), Duration.ofMillis(50), () -> {
            List<QueueTaskFuture<FreeStyleBuild>> futures = new ArrayList<>();
            for (int i = 0; i < builds; i++) {
                futures.add(project(Script.sleep(1)).scheduleBuild2(0));
            }
            for (QueueTaskFuture<FreeStyleBuild> future : futures) {
                r.assertBuildStatusSuccess(future.get(5, TimeUnit.MINUTES));
            }
        });
        TestUtil.awaitNoAgents(r);
        assertThat(peak, lessThanOrEqualTo(2));
        assertThat(agents.provisioned(), hasSize(builds));
    }

    /** As when the build that an agent was provisioned for is cancelled. */
    @Test
    void agentThatGetsNoBuildIsDestroyedButNotWhileItIsLaunched() throws Exception {
        Path release = agents.file("release");
        template.setCommandTimeout(90);
        template.setConnectTimeout(30);
        template.setProvisionCommand(agents.provisionCommandAfter(release));

        ScriptedCloudAgent node = TestUtil.addAgent(r, "local-aaaaa", cloud, template);
        String agent = node.getNodeName();
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, contains(agent));

        // If this gave up on the agent, the agent would never accept tasks.
        TestUtil.checkRetention(node);
        Files.createFile(release);
        TestUtil.awaitIdle(node);
        TestUtil.checkRetention(node);
        assertTrue(node.toComputer().isAcceptingTasks());
        assertThat(agents.destroyed(), empty());

        // The idle time is in whole minutes. Check that it is the one of the template, but do not wait for it.
        assertThat(
                Jenkins.XSTREAM2.toXML(node.getRetentionStrategy()),
                containsString("<idleMinutes>" + template.getRetentionTimeout() + "</idleMinutes>"));
        node.setRetentionStrategy(new OnceRetentionStrategy(0));
        TestUtil.checkRetention(node);
        await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, contains(agent));
        TestUtil.awaitNoAgents(r);
        assertThat(agents.provisioned(), contains(agent));
        assertFalse(TestUtil.hasRecord(agent));
    }

    enum Failure {
        EXIT_CODE("echo no capacity in region >&2\nexit 7\n", "exited with code 7", "no capacity in region"),
        PROVISION_TIMEOUT("echo creating\n" + Script.sleep(300), "Command timed out after 5 seconds", "creating"),
        CONNECT_TIMEOUT("echo started nothing\nexit 0\n", "did not connect within 5 seconds", "started nothing");

        final String script;
        final String message;
        final String output;

        Failure(String script, String message, String output) {
            this.script = script;
            this.message = message;
            this.output = output;
        }
    }

    /** The first agent fails to come up; it is destroyed and removed, and another one runs the build. */
    @ParameterizedTest
    @EnumSource(Failure.class)
    void failedProvisioningIsCleanedUpAndTriedAgain(Failure failure) throws Exception {
        Path failedOnce = agents.file("failed-once");
        template.setCommandTimeout(5);
        template.setConnectTimeout(failure == Failure.CONNECT_TIMEOUT ? 5 : 60);
        template.setProvisionCommand(
                agents.recordProvision() + Script.once(failedOnce, failure.script) + agents.startAgent());

        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, hasSize(1));
        String failed = agents.provisioned().get(0);
        if (failure == Failure.CONNECT_TIMEOUT) {
            // Let the second agent take as long as it needs.
            await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, contains(failed));
            template.setConnectTimeout(60);
        }
        FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(5, TimeUnit.MINUTES));

        assertThat(agents.provisioned(), contains(failed, build.getBuiltOnStr()));
        TestUtil.awaitNoAgents(r);
        assertThat(agents.destroyed(), containsInAnyOrder(failed, build.getBuiltOnStr()));
        assertThat(TestUtil.recordNames(), empty());
        // An expected kind of failure is reported with its output, not with a stack trace.
        List<LogRecord> warnings = logs.getRecords().stream()
                .filter(record -> record.getLevel() == Level.WARNING
                        && record.getLoggerName().startsWith(ScriptedCloud.class.getPackageName()))
                .toList();
        assertThat(warnings, hasSize(1));
        assertNull(warnings.get(0).getThrown());
        String warning = new SimpleFormatter().formatMessage(warnings.get(0));
        assertThat(warning, containsString("Provisioning of agent " + failed + " failed"));
        assertThat(warning, containsString(failure.message));
        assertThat(warning, containsString(failure.output));

        ProvisioningActivity activity = TestUtil.awaitCompletedActivity(failed);
        assertEquals(ProvisioningActivity.Status.FAIL, activity.getStatus());
        PhaseExecution launching = activity.getPhaseExecution(ProvisioningActivity.Phase.LAUNCHING);
        assertNotNull(launching);
        assertThat(launching.getAttachments(), hasSize(1));
        PhaseExecutionAttachment attachment = launching.getAttachments().get(0);
        assertThat(attachment.getTitle(), containsString(failure.message));
        assertEquals(
                ProvisioningActivity.Status.OK,
                TestUtil.awaitCompletedActivity(build.getBuiltOnStr()).getStatus());
    }

    /** Records when strategies after the one of this plugin are asked to provision. */
    @TestExtension("agentGetsNoBuildBeforeProvisionCommandHasSucceeded")
    public static class RemainingStrategies extends NodeProvisioner.Strategy {

        final AtomicInteger consulted = new AtomicInteger();

        @Override
        public NodeProvisioner.StrategyDecision apply(NodeProvisioner.StrategyState state) {
            consulted.incrementAndGet();
            return NodeProvisioner.StrategyDecision.PROVISIONING_COMPLETED;
        }
    }

    /**
     * Whatever a provision command that succeeded left running is part of what it created. Only a provision command
     * that may still be running is killed before the destroy command runs.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "A batch file cannot tell the ID of a process that it starts")
    void processLeftByProvisionCommandIsForDestroyCommandToStop() throws Exception {
        Path release = agents.file("release");
        Path alive = agents.file("alive");
        template.setProvisionCommand(
                Script.waitFor(release) + "sleep 300 > sleep.log 2>&1 &\necho $! > pid\n" + agents.provisionCommand());
        template.setDestroyCommand(
                "if kill \"$(cat pid)\"; then touch " + Script.quote(alive) + "; fi\n" + agents.destroyCommand());
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(TestUtil::recordNames, hasSize(1));
        String agent = TestUtil.recordNames().get(0);
        assertNotNull(TestUtil.record(agent).provisionCookie(), "while the command runs");

        Files.createFile(release);
        r.assertBuildStatusSuccess(future.get(2, TimeUnit.MINUTES));
        TestUtil.awaitDestroyed(agent);
        assertTrue(Files.exists(alive), "the process was left for the destroy command");
    }

    /** Otherwise it reconnects as soon as Jenkins closes the connection, which is a moment before the node is gone. */
    @Test
    void agentIsToldNotToReconnectWhenItIsRemoved() throws Exception {
        template.setProvisionCommand(agents.reconnectingProvisionCommand());
        // Nothing else stops the agent process.
        template.setDestroyCommand(agents.recordDestroy());

        FreeStyleBuild build = r.buildAndAssertSuccess(project());

        TestUtil.awaitDestroyed(build.getBuiltOnStr());
        await().atMost(Duration.ofSeconds(60)).until(() -> !agents.isAlive(build.getBuiltOnStr()));
    }

    /** The agent connects while the command is still running, and then the command fails. */
    @Test
    void agentGetsNoBuildBeforeProvisionCommandHasSucceeded() throws Exception {
        Path release = agents.file("release");
        template.setProvisionCommand(agents.recordProvision()
                + agents.startAgent()
                + Script.unlessExists(release, Script.waitFor(release) + "exit 1\n"));
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60))
                .until(() -> TestUtil.agents(r).stream().anyMatch(ScriptedCloudAgent::isConnectedWhileLaunching));
        String first = agents.provisioned().get(0);
        RemainingStrategies remaining = ExtensionList.lookupSingleton(RemainingStrategies.class);
        remaining.consulted.set(0);

        letProvisionerReview(5);
        assertFalse(future.getStartCondition().isDone());
        assertThat("no other agent is provisioned", agents.provisioned(), contains(first));
        assertEquals(0, remaining.consulted.get(), "nor are other clouds asked for one");

        Files.createFile(release);
        FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(2, TimeUnit.MINUTES));
        assertThat(agents.provisioned(), contains(first, build.getBuiltOnStr()));
    }

    @Test
    void removingAgentStopsItsProvisionCommand() throws Exception {
        Path release = agents.file("release");
        template.setProvisionCommand(agents.provisionCommandAfter(release));

        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, hasSize(1));
        String first = agents.provisioned().get(0);

        // As when a user deletes the agent.
        TestUtil.agent(r, first).terminate();

        assertNull(r.jenkins.getNode(first));
        TestUtil.awaitDestroyed(first);
        assertThat(agents.destroyed(), contains(first));
        assertNotEquals(
                ProvisioningActivity.Status.FAIL,
                TestUtil.awaitCompletedActivity(first).getStatus());

        // The build still waits, so another agent is provisioned.
        Files.createFile(release);
        FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(5, TimeUnit.MINUTES));
        assertThat(agents.provisioned(), contains(first, build.getBuiltOnStr()));
        assertFalse(agents.isRequested(first), "the first command went no further");
    }

    /** Its node is gone at once, so nothing takes it for an agent that is still coming. */
    @Test
    void buildDoesNotWaitForDestroyCommandOfAgentRemovedDuringLaunch() throws Exception {
        Path launching = agents.file("launching");
        Path release = agents.file("release");
        template.setProvisionCommand(
                agents.recordProvision() + Script.once(launching, Script.sleep(300)) + agents.startAgent());
        template.setDestroyCommand(Script.waitFor(release) + agents.destroyCommand());
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(launching));
        ScriptedCloudAgent first = TestUtil.agents(r).get(0);
        first.terminate();
        assertNull(r.jenkins.getNode(first.getNodeName()));

        try {
            FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(1, TimeUnit.MINUTES));
            assertThat(agents.provisioned(), contains(first.getNodeName(), build.getBuiltOnStr()));
            assertTrue(TestUtil.hasRecord(first.getNodeName()), "the destroy command is still running");
            assertThat(agents.destroyed(), not(hasItem(first.getNodeName())));
        } finally {
            Files.createFile(release);
        }
        TestUtil.awaitNoAgents(r);
        TestUtil.awaitNoRecords();
    }

    /** Jenkins would take the agent for one that is connecting for as long as its node is there. */
    @Test
    void buildDoesNotWaitForDestroyCommandOfAgentThatFailedToLaunch() throws Exception {
        Path failedOnce = agents.file("failed-once");
        Path release = agents.file("release");
        template.setProvisionCommand(
                agents.recordProvision() + Script.once(failedOnce, "exit 1\n") + agents.startAgent());
        template.setDestroyCommand(Script.waitFor(release) + agents.destroyCommand());
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);

        try {
            FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(45, TimeUnit.SECONDS));
            String failed = agents.provisioned().get(0);
            assertThat(agents.provisioned(), contains(failed, build.getBuiltOnStr()));
            assertNull(r.jenkins.getNode(failed));
            assertTrue(TestUtil.hasRecord(failed), "the destroy command is still running");
            assertThat(agents.destroyed(), not(hasItem(failed)));
        } finally {
            Files.createFile(release);
        }
        TestUtil.awaitNoAgents(r);
        TestUtil.awaitNoRecords();
    }

    /**
     * As when a script removes the node. The provision command is stopped before the destroy command runs, so that it
     * creates nothing afterwards that would never be destroyed.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "A batch file cannot tell its process ID")
    void removingNodeStopsProvisionCommandBeforeDestroyCommandRuns() throws Exception {
        Path pid = agents.file("provision-pid");
        Path alive = agents.file("alive");
        template.setProvisionCommand(agents.recordProvision() + Script.writePid(pid) + Script.sleep(300));
        template.setDestroyCommand("if kill -0 \"$(cat " + Script.quote(pid) + ")\" 2>/dev/null; then touch "
                + Script.quote(alive) + "; fi\n"
                + agents.destroyCommand());
        ScriptedCloudAgent agent = TestUtil.addAgent(r, "local-aaaaa", cloud, template);
        await().atMost(Duration.ofSeconds(60))
                .until(() -> agents.provisioned().contains("local-aaaaa") && Files.exists(pid));
        long provisionPid = TestUtil.readPid(pid);

        r.jenkins.removeNode(agent);

        await().atMost(Duration.ofSeconds(60)).until(agents::destroyed, contains("local-aaaaa"));
        assertFalse(Files.exists(alive), "the provision command was dead when the destroy command ran");
        assertFalse(TestUtil.isAlive(provisionPid));
        TestUtil.awaitDestroyed("local-aaaaa");
    }

    /** The page that core has for inbound agents would tell how to start one by hand, and claim that it cannot connect. */
    @Test
    void pageOfLaunchingAgentSaysThatItConnectsByItself() throws Exception {
        template.setProvisionCommand(agents.recordProvision() + Script.sleep(300));
        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, hasSize(1));
        String agent = agents.provisioned().get(0);

        String page =
                r.createWebClient().getPage(r.jenkins.getNode(agent)).getBody().asNormalizedText();

        assertThat(page, containsString("connects by itself"));
        assertThat(page, not(containsString("agent.jar")));
        assertThat(page, not(containsString("TCP port is disabled")));
        assertThat(page, not(containsString("WebSockets are not supported")));
        future.cancel(true);
        TestUtil.agent(r, agent).terminate();
    }

    @Test
    void garbageCollectionRunsDestroyCommandAgainAfterItFailed() throws Exception {
        Path failedOnce = agents.file("destroy-failed-once");
        template.setDestroyCommand(Script.once(failedOnce, "exit 1\n") + agents.destroyCommand());

        String agent = r.buildAndAssertSuccess(project()).getBuiltOnStr();
        TestUtil.awaitNoAgents(r);
        // Kept as the record of what is left to destroy.
        AgentStateDirectory.Record record = TestUtil.awaitDestroyFailed(agent);
        assertTrue(Files.exists(failedOnce));
        assertThat(agents.destroyed(), empty());
        assertTrue(
                AgentStateDirectory.get().directory(agent).isDirectory(),
                "kept for the next run of the destroy command");
        assertThat(record.lastFailure(), containsString("exited with code 1"));

        TestUtil.collectGarbage();

        assertThat(agents.destroyed(), contains(agent));
        assertFalse(TestUtil.hasRecord(agent));
    }

    @Test
    void outputOfDestroyCommandThatTimesOutIsLogged() throws Exception {
        Path detached = agents.file("detached");
        template.setDestroyCommand(
                Script.unlessExists(detached, "echo waiting for volume to detach\n" + Script.sleep(300))
                        + agents.destroyCommand());
        template.setCommandTimeout(3);
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        TestUtil.agent(r, agent).terminate();

        TestUtil.awaitDestroyFailed(agent);
        List<String> warnings = warningsContaining("timed out after 3 seconds");
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0), containsString("waiting for volume to detach"));
        Files.createFile(detached);
        TestUtil.collectGarbage();
        assertFalse(TestUtil.hasRecord(agent));
    }

    @Test
    void agentDeletedInUiIsDestroyed() throws Exception {
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        assertEquals(200, TestUtil.post(r.createWebClient(), "computer/" + agent + "/doDelete"));

        assertNull(r.jenkins.getNode(agent));
        TestUtil.awaitDestroyed(agent);
        assertThat(agents.destroyed(), contains(agent));
    }

    /** A destroy command may run for minutes, which a request must not. */
    @Test
    void deletingAgentInUiDoesNotWaitForSlowDestroyCommand() throws Exception {
        Path started = agents.file("destroy-started");
        Path release = agents.file("release");
        template.setDestroyCommand(agents.slowDestroyCommand(started, release));
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        assertEquals(200, TestUtil.post(r.createWebClient(), "computer/" + agent + "/doDelete"));

        assertNull(r.jenkins.getNode(agent));
        await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(started));
        assertTrue(TestUtil.hasRecord(agent), "the destroy command is still running");
        assertThat(agents.destroyed(), empty());
        Files.createFile(release);
        TestUtil.awaitDestroyed(agent);
        assertThat(agents.destroyed(), contains(agent));
    }
    /**
     * What an agent was made of exists until its destroy command has succeeded, however often the agent is removed, as
     * when a user deletes it again.
     */
    @Test
    void agentThatIsBeingDestroyedStillCountsAgainstCap() throws Exception {
        cloud.setInstanceCap(1);
        Path started = agents.file("destroy-started");
        Path release = agents.file("release");
        template.setDestroyCommand(agents.slowDestroyCommand(started, release));
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        ScriptedCloudAgent node = TestUtil.agent(r, agent);

        node.terminate();
        assertNull(r.jenkins.getNode(agent));
        await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(started));
        node.terminate();

        QueueTaskFuture<FreeStyleBuild> future = project().scheduleBuild2(0);
        try {
            letProvisionerReview(3);
            assertThat(agents.provisioned(), contains(agent));
            assertFalse(future.getStartCondition().isDone());
        } finally {
            Files.createFile(release);
        }
        FreeStyleBuild build = r.assertBuildStatusSuccess(future.get(2, TimeUnit.MINUTES));
        assertThat(agents.provisioned(), contains(agent, build.getBuiltOnStr()));
        TestUtil.awaitNoAgents(r);
        assertThat("once each", agents.destroyed(), contains(agent, build.getBuiltOnStr()));
    }

    /**
     * While a command runs for an agent, no other command is started for it: one agent whose destroy command hangs must
     * not hold up another, nor be destroyed twice at once.
     */
    @Test
    void agentThatIsAlreadyBeingDestroyedIsSkipped() throws Exception {
        TestUtil.createRecord("local-aaaaa", "test", template);
        TestUtil.createRecord("local-bbbbb", "test", template);

        // As while a provision or destroy command runs for the agent.
        assertTrue(AgentStateDirectory.get().tryClaim("local-aaaaa"));
        try {
            TestUtil.collectGarbage();
            assertThat(agents.destroyed(), contains("local-bbbbb"));
            assertTrue(TestUtil.hasRecord("local-aaaaa"));
        } finally {
            AgentStateDirectory.get().release("local-aaaaa");
        }

        TestUtil.collectGarbage();
        assertThat(agents.destroyed(), containsInAnyOrder("local-aaaaa", "local-bbbbb"));
        assertFalse(TestUtil.hasRecord("local-aaaaa"));
    }

    /** Reloading replaces the node objects, but the launch goes on. */
    @Test
    void agentThatWasLaunchingDuringReloadCountsAsLaunched() throws Exception {
        Path release = agents.file("release");
        template.setProvisionCommand(agents.provisionCommandAfter(release));
        r.jenkins.save();
        Node before = TestUtil.addAgent(r, "local-aaaaa", cloud, template);
        String agent = before.getNodeName();
        await().atMost(Duration.ofSeconds(60)).until(agents::provisioned, contains(agent));

        r.jenkins.reload();

        ScriptedCloudAgent after = TestUtil.agent(r, agent);
        assertNotNull(after);
        assertNotSame(before, after);
        assertFalse(after.isLaunched());
        Files.createFile(release);
        Computer computer = after.toComputer();
        await().atMost(Duration.ofSeconds(60)).until(computer::isOnline);
        await().atMost(Duration.ofSeconds(10)).until(after::isLaunched);
        assertFalse(computer.isLaunchSupported());
    }

    @Test
    void garbageCollectionDealsWithRecordsThatHaveNoAgent() throws Exception {
        AgentStateDirectory state = AgentStateDirectory.get();
        // Jenkins stopped after the provision command began, and the node is gone. The destroy command runs.
        TestUtil.createRecord("local-aaaaa", "test", template);
        // Jenkins stopped after the record was written and before anything else happened. It runs all the same.
        state.write("local-bbbbb", new AgentStateDirectory.Record("test", "local"));
        // The template is gone. There is no command to run, so the record stays until someone restores the template or
        // cleans up.
        File templateGone = TestUtil.createRecord("gone-aaaaa", "test", "gone");
        // Likewise if the whole cloud is gone.
        TestUtil.createRecord("local-ccccc", "deleted", "local");
        // A damaged record does not say what it stands for. It is left alone, and does not keep garbage collection
        // from the others.
        File damaged = state.directory("damaged-aaaaa");
        assertTrue(damaged.mkdirs());
        Files.writeString(state.recordFile("damaged-aaaaa").toPath(), "<agent><cloud>te");
        // A directory without a record is not something that this plugin made.
        File stray = new File(state.root(), "stray-aaaaa");
        assertTrue(stray.mkdirs());
        // This is not an agent name at all.
        File other = new File(state.root(), "Not An Agent");
        assertTrue(other.mkdirs());
        // As when Jenkins starts.
        state.load();

        TestUtil.collectGarbage();

        assertThat(agents.destroyed(), containsInAnyOrder("local-aaaaa", "local-bbbbb"));
        assertThat(TestUtil.recordNames(), contains("gone-aaaaa", "local-ccccc"));
        assertTrue(templateGone.isDirectory());
        assertThat(
                TestUtil.record("gone-aaaaa").lastFailure(),
                containsString("template gone of cloud test no longer exists"));
        assertThat(
                TestUtil.record("local-ccccc").lastFailure(),
                containsString("template local of cloud deleted no longer exists"));
        assertTrue(damaged.isDirectory());
        assertTrue(state.recordFile("damaged-aaaaa").isFile());
        assertTrue(stray.isDirectory());
        assertTrue(other.isDirectory());
        assertThat(agents.provisioned(), empty());
    }

    /** An agent refers to its template, so an administrator who corrects a destroy command need do no more. */
    @Test
    void correctionToTemplateAppliesToAgentsThatAlreadyExist() throws Exception {
        template.setDestroyCommand("echo typo\nexit 1");
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        TestUtil.agent(r, agent).terminate();
        TestUtil.awaitDestroyFailed(agent);

        // Saving the cloud replaces its templates.
        cloud.setTemplates(List.of(agents.template("local", "local")));
        TestUtil.collectGarbage();

        assertThat(agents.destroyed(), contains(agent));
        assertFalse(TestUtil.hasRecord(agent));
    }

    @Test
    void failureToDestroyIsLoggedAgainOnlyIfItIsAnother() throws Exception {
        Path detached = agents.file("detached");
        template.setDestroyCommand(
                Script.unlessExists(detached, "echo still attached\nexit 3\n") + "echo still there\nexit 4\n");
        TestUtil.createRecord("local-aaaaa", "test", template);

        TestUtil.collectGarbage();
        TestUtil.collectGarbage();
        assertThat(
                warningsContaining("destroy command for local-aaaaa"), contains(containsString("exited with code 3")));

        Files.createFile(detached);
        TestUtil.collectGarbage();
        TestUtil.collectGarbage();
        assertThat(
                warningsContaining("destroy command for local-aaaaa"),
                containsInAnyOrder(containsString("exited with code 3"), containsString("exited with code 4")));
        assertThat(TestUtil.record("local-aaaaa").lastFailure(), containsString("exited with code 4"));
    }

    private List<String> warningsContaining(String text) {
        return TestUtil.warnings(logs).stream()
                .filter(message -> message.contains(text))
                .toList();
    }

    @Test
    void recordDoesNotNameJavaClasses() throws Exception {
        TestUtil.createRecord("local-aaaaa", "test", template);

        String xml = Files.readString(
                AgentStateDirectory.get().recordFile("local-aaaaa").toPath());

        assertThat(xml, containsString("<agent>"));
        assertThat(xml, containsString("<cloud>test</cloud>"));
        assertThat(xml, containsString("<template>local</template>"));
        assertThat(xml, not(containsString("scripted_cloud")));
        assertThat(xml, not(containsString("java.util")));
        AgentStateDirectory.Record record = TestUtil.record("local-aaaaa");
        assertNotNull(record);
        assertEquals("test", record.cloud());
        assertEquals("local", record.template());
        assertNull(record.lastFailure());
    }

    private void letOperatorManageNodes() {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Computer.CREATE, Computer.CONFIGURE, Computer.EXTENDED_READ, Computer.CONNECT)
                .everywhere()
                .to("operator"));
    }

    private CLICommandInvoker.Result createNodeAsOperator(String xml) {
        return new CLICommandInvoker(r, "create-node")
                .asUser("operator")
                .withStdin(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))
                .invoke();
    }

    /** A rewritten node cannot pick another template's destroy command. The record in the state directory decides. */
    @Test
    void rewrittenAgentDoesNotChooseDestroyCommand() throws Exception {
        letOperatorManageNodes();
        ScriptedCloudAgentTemplate other = new ScriptedCloudAgentTemplate("other");
        other.setLabelString("other");
        other.setProvisionCommand("exit 1");
        other.setDestroyCommand(Script.touch(agents.file("other-destroy-ran")));
        cloud.setTemplates(List.of(template, other));
        Path failedOnce = agents.file("destroy-failed-once");
        template.setDestroyCommand(Script.once(failedOnce, "exit 1\n") + agents.destroyCommand());
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);

        String xml = Jenkins.XSTREAM2.toXML(r.jenkins.getNode(agent));
        assertThat(xml, containsString("<templateName>local</templateName>"));

        // The node goes away, but the instance and its record do not.
        TestUtil.agent(r, agent).terminate();
        assertNull(r.jenkins.getNode(agent));
        TestUtil.awaitDestroyFailed(agent);

        CLICommandInvoker.Result result = createNodeAsOperator(
                xml.replace("<templateName>local</templateName>", "<templateName>other</templateName>"));
        assertEquals(0, result.returnCode(), result.stderr());
        ScriptedCloudAgent rewritten = TestUtil.agent(r, agent);
        assertEquals("other", rewritten.getTemplateName());

        // What is left is destroyed with the command of the template that the record names.
        rewritten.terminate();
        assertNull(r.jenkins.getNode(agent));
        TestUtil.awaitDestroyed(agent);
        assertThat(agents.destroyed(), contains(agent));
        assertFalse(Files.exists(agents.file("other-destroy-ran")));
    }

    /** Not even by users who may configure nodes, or by administrators. */
    @ParameterizedTest
    @ValueSource(strings = {"operator", "admin"})
    void agentCannotBeReconfigured(String user) throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Computer.CONFIGURE, Computer.EXTENDED_READ)
                .everywhere()
                .to("operator"));
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        Node before = r.jenkins.getNode(agent);
        String xml = Jenkins.XSTREAM2.toXML(before);

        JenkinsRule.WebClient wc =
                r.createWebClient().withThrowExceptionOnFailingStatusCode(false).login(user);
        HtmlPage page = wc.getPage(before, "configure");
        assertEquals(200, page.getWebResponse().getStatusCode());
        assertThat(page.asNormalizedText(), containsString("cannot be changed here"));
        assertThat(page.asNormalizedText(), containsString("Provisioned by cloud test from template local"));
        assertThat(page.asNormalizedText(), containsString("Usage"));
        for (String path : List.of("configSubmit", "config.xml", "submitDescription?description=x")) {
            assertEquals(403, TestUtil.post(wc, "computer/" + agent + "/" + path), path);
        }
        CLICommandInvoker.Result result = new CLICommandInvoker(r, "update-node")
                .asUser(user)
                .withStdin(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))
                .invokeWithArgs(agent);
        assertThat(result.stderr(), containsString("missing the Agent/Configure permission"));

        assertSame(before, r.jenkins.getNode(agent));
        assertEquals(xml, Jenkins.XSTREAM2.toXML(before));
        assertEquals(agent, r.buildAndAssertSuccess(project()).getBuiltOnStr());
    }
}
