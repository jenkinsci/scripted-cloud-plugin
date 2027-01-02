package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.model.queue.QueueTaskFuture;
import hudson.slaves.NodeProvisioner;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** A cloud named {@code docker} with one template, which tests may change before they run builds. */
@WithJenkins
class DockerCloudTest extends AbstractDockerCloudTest {

    /** True only inside a container. */
    private static final String IN_CONTAINER = "test -f /.dockerenv && echo \"in container $(hostname) as $NODE_NAME\"";

    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @AutoClose
    private final LogRecorder logs =
            new LogRecorder().recordPackage(ScriptedCloud.class, Level.FINE).record(NodeProvisioner.class, Level.FINE);

    private JenkinsRule r;

    private ScriptedCloudAgentTemplate template;

    private ScriptedCloud cloud;

    @BeforeEach
    void beforeEach(JenkinsRule rule) throws Exception {
        r = rule;
        template = docker.template();
        cloud = TestUtil.addCloud(r, "docker", template);
    }

    private FreeStyleProject project(String script) throws Exception {
        return TestUtil.configure(r.createFreeStyleProject(), "docker", script);
    }

    private void awaitNoAgentsAndNoContainers() {
        TestUtil.awaitNoAgents(r);
        await().atMost(Duration.ofMinutes(2)).until(docker::containers, empty());
    }

    @Test
    void freestyleBuildRunsInContainerThatIsThenRemoved() throws Exception {
        FreeStyleBuild build = r.buildAndAssertSuccess(project(IN_CONTAINER));

        String agent = build.getBuiltOnStr();
        assertThat(agent, matchesPattern("docker-[bcdfghjklmnpqrstvwxz0-9]{5}"));
        r.assertLogContains("as " + agent, build);
        awaitNoAgentsAndNoContainers();
        assertThat(docker.provisioned(), contains(agent));
        assertThat(docker.destroyed(), contains(agent));
        assertThat(TestUtil.recordNames(), empty());
    }

    @Test
    void pipelineBuildRunsInContainerThatIsThenRemoved() throws Exception {
        WorkflowJob project = r.createProject(WorkflowJob.class);
        project.setDefinition(new CpsFlowDefinition("node('docker') {\n  sh '''" + IN_CONTAINER + "'''\n}", true));

        WorkflowRun build = r.buildAndAssertSuccess(project);

        assertThat(docker.provisioned(), hasSize(1));
        r.assertLogContains("as " + docker.provisioned().get(0), build);
        awaitNoAgentsAndNoContainers();
        assertThat(docker.destroyed(), contains(docker.provisioned().get(0)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void agentConnectsOverTcpOrWebSocket(boolean webSocket) throws Exception {
        template.setProvisionCommand(
                docker.provisionCommand(Docker.IMAGE, webSocket ? "--env JENKINS_WEB_SOCKET=true" : ""));

        String agent = TestUtil.addIdleAgent(r, "docker-aaaaa", cloud, template);

        assertThat(docker.containers(), contains(agent));
        String agentLog = Docker.run("docker", "logs", agent);
        if (webSocket) {
            assertThat(agentLog, containsString("WebSocket connection open"));
        } else {
            assertThat(agentLog, containsString("JNLP4-connect"));
            assertThat(agentLog, not(containsString("WebSocket")));
        }
        assertEquals(agent, r.buildAndAssertSuccess(project(IN_CONTAINER)).getBuiltOnStr());
        awaitNoAgentsAndNoContainers();
    }

    @Test
    void parallelBranchesGetOneContainerEachWithinCap() throws Throwable {
        int branches = 4;
        cloud.setInstanceCap(2);
        StringBuilder script = new StringBuilder("def branches = [:]\n");
        for (int i = 0; i < branches; i++) {
            script.append("branches['b")
                    .append(i)
                    .append("'] = { node('docker') { sh '''sleep 3; ")
                    .append(IN_CONTAINER)
                    .append("''' } }\n");
        }
        script.append("parallel branches\n");
        WorkflowJob project = r.createProject(WorkflowJob.class);
        project.setDefinition(new CpsFlowDefinition(script.toString(), true));

        // Each look starts a process.
        int peak = TestUtil.peakDuring(
                () -> docker.containers().size(), Duration.ofMillis(250), () -> r.buildAndAssertSuccess(project));

        awaitNoAgentsAndNoContainers();
        // Long enough for the provisioner to act on demand it might still wrongly see.
        Thread.sleep(5000);
        assertThat(docker.provisioned(), hasSize(branches));
        for (String agent : docker.provisioned()) {
            r.assertLogContains("as " + agent, project.getLastBuild());
        }
        assertThat(peak, lessThanOrEqualTo(2));
        assertThat(peak, greaterThanOrEqualTo(1));
        assertThat(docker.containers(), empty());
    }

    @Test
    void imageThatCannotBeRunLeavesNothingBehind() throws Exception {
        template.setProvisionCommand(docker.provisionCommand(Docker.IMAGE + ":does-not-exist", ""));

        QueueTaskFuture<FreeStyleBuild> future = project("true").scheduleBuild2(0);
        // Provisioning is tried again for as long as the build waits.
        await().atMost(Duration.ofMinutes(2)).until(docker::destroyed, hasSize(greaterThanOrEqualTo(2)));
        r.jenkins.getQueue().clear();
        future.cancel(true);

        awaitNoAgentsAndNoContainers();
        await().atMost(Duration.ofMinutes(1)).until(TestUtil::recordNames, empty());
        assertEquals(docker.provisioned(), docker.destroyed());
    }

    @Test
    void containerKilledDuringBuildIsCleanedUp() throws Exception {
        FreeStyleProject project = project("echo in-container; sleep 300");
        FreeStyleBuild build = project.scheduleBuild2(0).waitForStart();
        r.waitForMessage("in-container", build);
        String agent = build.getBuiltOnStr();
        assertNotNull(r.jenkins.getNode(agent));
        assertThat(docker.containers(), contains(agent));

        Docker.run("docker", "kill", agent);

        r.assertBuildStatus(Result.FAILURE, r.waitForCompletion(build));
        awaitNoAgentsAndNoContainers();
        assertThat(docker.provisioned(), contains(agent));
        assertThat(docker.destroyed(), contains(agent));
        assertThat(TestUtil.recordNames(), empty());
        // Nothing queued any more, so nothing else was provisioned.
        TimeUnit.SECONDS.sleep(3);
        assertThat(docker.provisioned(), hasSize(1));
    }
}
