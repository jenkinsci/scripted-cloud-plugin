package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;

import java.time.Duration;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** A controller restart while a Pipeline build is using a container. */
class DockerRestartTest extends AbstractDockerCloudTest {

    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void pipelineBuildContinuesInItsContainer() throws Throwable {
        sessions.then(r -> {
            // Agents connect over TCP, and must find the same port again after the restart.
            r.jenkins.setSlaveAgentPort(r.jenkins.getTcpSlaveAgentListener().getAdvertisedPort());
            TestUtil.addCloud(r, "docker", docker.template());
            WorkflowJob project = r.createProject(WorkflowJob.class, "p");
            project.setDefinition(new CpsFlowDefinition(
                    "node('docker') {\n"
                            + "  sh 'test -f /.dockerenv && echo before on $NODE_NAME && touch marker'\n"
                            + "  semaphore 'wait'\n"
                            + "  sh 'test -f marker && echo after on $NODE_NAME'\n"
                            + "}",
                    true));
            WorkflowRun build = project.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", build);
        });
        sessions.then(r -> {
            WorkflowRun build =
                    r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            assertThat(docker.provisioned(), hasSize(1));
            String agent = docker.provisioned().get(0);
            assertThat(docker.containers(), contains(agent));

            SemaphoreStep.success("wait/1", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(build));
            r.assertLogContains("before on " + agent, build);
            r.assertLogContains("after on " + agent, build);
            assertThat(docker.provisioned(), contains(agent));
            await().atMost(Duration.ofMinutes(2)).until(docker::destroyed, contains(agent));
            await().atMost(Duration.ofMinutes(2)).until(docker::containers, empty());
            TestUtil.awaitNoAgents(r);
        });
    }
}
