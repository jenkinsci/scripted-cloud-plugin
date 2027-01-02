package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.ExtensionList;
import hudson.Functions;
import hudson.Util;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.LoadStatistics;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.tasks.BatchFile;
import hudson.tasks.Shell;
import hudson.util.StreamTaskListener;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import java.util.logging.SimpleFormatter;
import java.util.stream.Stream;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.junit.jupiter.api.function.Executable;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;

final class TestUtil {

    private TestUtil() {}

    /**
     * Schedules one build each of this many new projects that ask for the given label, or for no label, and waits
     * until all of them wait for an executor.
     */
    static void queue(JenkinsRule r, @CheckForNull Label label, int count) throws IOException {
        LoadStatistics load = label == null ? r.jenkins.unlabeledLoad : label.loadStatistics;
        int before = load.computeSnapshot().getQueueLength();
        for (int i = 0; i < count; i++) {
            FreeStyleProject project = r.createFreeStyleProject();
            // Also for null: a project created while Jenkins has no agents is otherwise tied to the built-in node.
            project.setAssignedLabel(label);
            project.scheduleBuild2(0);
        }
        await().atMost(Duration.ofSeconds(60))
                .until(
                        () -> {
                            r.jenkins.getQueue().maintain();
                            return load.computeSnapshot().getQueueLength();
                        },
                        equalTo(before + count));
    }

    /** A template whose commands return at once and start nothing. */
    static ScriptedCloudAgentTemplate template(String name, String labels) {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate(name);
        template.setLabelString(labels);
        template.setProvisionCommand("exit 0");
        template.setDestroyCommand("exit 0");
        return template;
    }

    /** Adds a cloud with one template to a Jenkins that runs no builds on the built-in node. */
    static ScriptedCloud addCloud(JenkinsRule r, String name, ScriptedCloudAgentTemplate template) throws IOException {
        r.jenkins.setNumExecutors(0);
        ScriptedCloud cloud = new ScriptedCloud(name);
        cloud.setTemplates(List.of(template));
        r.jenkins.clouds.add(cloud);
        return cloud;
    }

    /** Adds an agent that no build asked for, and does not wait for it to be launched. */
    static ScriptedCloudAgent addAgent(
            JenkinsRule r, String name, ScriptedCloud cloud, ScriptedCloudAgentTemplate template) throws Exception {
        ScriptedCloudAgent agent = new ScriptedCloudAgent(name, cloud, template);
        r.jenkins.addNode(agent);
        return agent;
    }

    /** Adds an agent that no build asked for, and waits until it is ready for one. Returns its name. */
    static String addIdleAgent(JenkinsRule r, String name, ScriptedCloud cloud, ScriptedCloudAgentTemplate template)
            throws Exception {
        awaitIdle(addAgent(r, name, cloud, template));
        return name;
    }

    /** Waits until an agent has been launched and is ready for a build. */
    static void awaitIdle(ScriptedCloudAgent agent) {
        await().atMost(Duration.ofMinutes(2))
                .until(() -> agent.toComputer() instanceof ScriptedCloudComputer computer
                        && computer.isOnline()
                        && !computer.isLaunching()
                        && computer.isAcceptingTasks());
    }

    /** The one entry that the statistics have for an agent. */
    static ProvisioningActivity activity(String agent) {
        List<ProvisioningActivity> activities = CloudStatistics.get().getActivities().stream()
                .filter(activity -> agent.equals(activity.getId().getNodeName()))
                .toList();
        assertEquals(1, activities.size(), () -> "activities of " + agent + ": " + activities);
        return activities.get(0);
    }

    /** Waits until the statistics take an agent for gone, which is just after its node is. */
    static ProvisioningActivity awaitCompletedActivity(String agent) {
        return await().atMost(Duration.ofSeconds(30))
                .until(
                        () -> activity(agent),
                        activity -> activity.getCurrentPhase() == ProvisioningActivity.Phase.COMPLETED);
    }

    /** Does what Jenkins does about once a minute: asks the retention strategy whether to keep the agent. */
    static void checkRetention(ScriptedCloudAgent agent) {
        ScriptedCloudComputer computer = (ScriptedCloudComputer) agent.toComputer();
        Queue.withLock(() -> {
            computer.getRetentionStrategy().check(computer);
        });
    }

    /** Has a project run on agents with the given label. */
    static FreeStyleProject configure(FreeStyleProject project, String label) throws IOException {
        project.setAssignedLabel(Label.get(label));
        return project;
    }

    /** Has a project run a shell script, or a batch file on Windows, on agents with the given label. */
    static FreeStyleProject configure(FreeStyleProject project, String label, String script) throws IOException {
        project.getBuildersList().add(Functions.isWindows() ? new BatchFile(script) : new Shell(script));
        return configure(project, label);
    }

    /** Sends a POST request with a crumb, and returns the status of the response. */
    static int post(JenkinsRule.WebClient wc, String path) throws IOException {
        return postForResponse(wc, path).getStatusCode();
    }

    /** Sends a POST request with a crumb. */
    static WebResponse postForResponse(JenkinsRule.WebClient wc, String path) throws IOException {
        return wc.getPage(new WebRequest(wc.createCrumbedUrl(path), HttpMethod.POST))
                .getWebResponse();
    }

    /** Runs something, and returns the highest count seen in the meantime, when looking at these intervals. */
    static int peakDuring(IntSupplier count, Duration interval, Executable action) throws Throwable {
        AtomicInteger peak = new AtomicInteger();
        Thread watcher = new Thread(() -> {
            try {
                while (true) {
                    peak.accumulateAndGet(count.getAsInt(), Math::max);
                    Thread.sleep(interval);
                }
            } catch (InterruptedException | RuntimeException e) {
                // done
            }
        });
        watcher.start();
        try {
            action.execute();
        } finally {
            watcher.interrupt();
            watcher.join();
        }
        return peak.get();
    }

    /** The process ID that a command wrote to a file. */
    static long readPid(Path file) throws IOException {
        return Long.parseLong(Files.readString(file).trim());
    }

    static boolean isAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    static void collectGarbage() throws InterruptedException {
        ExtensionList.lookupSingleton(GarbageCollection.class).execute(StreamTaskListener.fromStderr());
    }

    static List<ScriptedCloudAgent> agents(JenkinsRule r) {
        return Util.filter(r.jenkins.getNodes(), ScriptedCloudAgent.class);
    }

    /** The agent of this name, if its node exists. */
    @CheckForNull
    static ScriptedCloudAgent agent(JenkinsRule r, String name) {
        return (ScriptedCloudAgent) r.jenkins.getNode(name);
    }

    /** Waits until the node of an agent is gone, which is before its destroy command has run. */
    static void awaitNodeRemoved(JenkinsRule r, String agent) {
        await().atMost(Duration.ofMinutes(2)).until(() -> r.jenkins.getNode(agent) == null);
    }

    /** The warnings that were logged, as they read in the system log. */
    static List<String> warnings(LogRecorder logs) {
        return logs.getRecords().stream()
                .filter(record -> record.getLevel() == Level.WARNING)
                .map(new SimpleFormatter()::formatMessage)
                .toList();
    }

    /**
     * Writes the record of an agent that was provisioned from the given template and creates its directory, as if the
     * agent itself were already gone. Returns the directory.
     */
    static File createRecord(String agent, String cloud, ScriptedCloudAgentTemplate template) throws IOException {
        return createRecord(agent, cloud, template.getName());
    }

    /** Likewise, for a template that need not exist. */
    static File createRecord(String agent, String cloud, String template) throws IOException {
        return AgentStateDirectory.get().create(agent, new AgentStateDirectory.Record(cloud, template));
    }

    /** The record of an agent, if it has one. */
    @CheckForNull
    static AgentStateDirectory.Record record(String agent) {
        return AgentStateDirectory.get().get(agent);
    }

    /** Whether anything is kept for an agent. */
    static boolean hasRecord(String agent) {
        return record(agent) != null;
    }

    /** Names of the agents that anything is kept for, in alphabetical order. */
    static List<String> recordNames() {
        return List.copyOf(AgentStateDirectory.get().records().keySet());
    }

    /**
     * Stops the provision commands that are still running. Nothing stops them when Jenkins does, and in a test their
     * threads would carry on in the Jenkins of the next test.
     */
    static void stopLaunches(JenkinsRule r) {
        List<ScriptedCloudComputer> computers = Stream.of(r.jenkins.getComputers())
                .filter(ScriptedCloudComputer.class::isInstance)
                .map(ScriptedCloudComputer.class::cast)
                .toList();
        computers.forEach(ScriptedCloudComputer::cancelLaunch);
        await().atMost(Duration.ofMinutes(1))
                .until(() -> computers.stream().noneMatch(ScriptedCloudComputer::isLaunching));
    }

    /**
     * Removes the agents that are left, and waits until no command is running for any agent. Agents are destroyed in
     * the background, which may outlast the test, and Windows does not delete the working directory of a process.
     */
    static void removeAgents(JenkinsRule r) throws Exception {
        stopLaunches(r);
        for (ScriptedCloudAgent agent : agents(r)) {
            agent.terminate();
        }
        // Runs the destroy commands that have not been started yet.
        collectGarbage();
        await().atMost(Duration.ofMinutes(2)).until(() -> recordNames().stream().noneMatch(TestUtil::isBusy));
    }

    /** Whether a provision or destroy command is running for an agent. */
    private static boolean isBusy(String agent) {
        AgentStateDirectory state = AgentStateDirectory.get();
        if (!state.tryClaim(agent)) {
            return true;
        }
        state.release(agent);
        return false;
    }

    /** Waits until the destroy command has succeeded for every agent that has been removed. */
    static void awaitNoRecords() {
        await().atMost(Duration.ofMinutes(2)).until(TestUtil::recordNames, empty());
    }

    /** Waits until the destroy command has succeeded for an agent that has been removed. */
    static void awaitDestroyed(String agent) {
        await().atMost(Duration.ofMinutes(2)).until(() -> !hasRecord(agent));
    }

    /**
     * Waits until the destroy command has failed for an agent that has been removed, and nothing is being done about
     * the agent any more. Returns what is kept of it.
     */
    static AgentStateDirectory.Record awaitDestroyFailed(String agent) {
        return await().atMost(Duration.ofMinutes(2)).until(() -> failedRecord(agent), Objects::nonNull);
    }

    @CheckForNull
    private static AgentStateDirectory.Record failedRecord(String agent) {
        AgentStateDirectory state = AgentStateDirectory.get();
        AgentStateDirectory.Record record = state.get(agent);
        if (record == null || record.lastFailure() == null || !state.tryClaim(agent)) {
            return null;
        }
        state.release(agent);
        return record;
    }

    /** Whether the destroy command has run for an agent since its node was removed, with whatever outcome. */
    private static boolean isDealtWith(String agent) {
        return record(agent) == null || failedRecord(agent) != null;
    }

    static List<String> agentNames(JenkinsRule r) {
        return agents(r).stream().map(Node::getNodeName).toList();
    }

    /**
     * Waits until the node of every agent has been removed and its destroy command has run, which happens in that
     * order.
     */
    static void awaitNoAgents(JenkinsRule r) {
        await().atMost(Duration.ofMinutes(2)).until(() -> agentNames(r), empty());
        await().atMost(Duration.ofMinutes(2)).until(() -> recordNames().stream().allMatch(TestUtil::isDealtWith));
    }

    static List<CredentialBinding> bindings(String... variablesAndIds) {
        return Stream.iterate(0, i -> i < variablesAndIds.length, i -> i + 2)
                .map(i -> new CredentialBinding(variablesAndIds[i], variablesAndIds[i + 1]))
                .toList();
    }
}
