package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import hudson.ExtensionList;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/** The packaged plugin in a Jenkins that runs as a process of its own, as it does in production. */
class DockerRealJenkinsTest extends AbstractDockerCloudTest {

    @RegisterExtension
    private final RealJenkinsExtension jenkins = new RealJenkinsExtension();

    @Test
    void buildRunsInContainerThatIsThenRemoved() throws Throwable {
        String provisionCommand = docker.provisionCommand(Docker.IMAGE, "");
        String destroyCommand = docker.destroyCommand();

        String agent = jenkins.then(r -> {
            ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("docker");
            template.setLabelString("docker");
            template.setProvisionCommand(provisionCommand);
            template.setDestroyCommand(destroyCommand);
            TestUtil.addCloud(r, "docker", template);
            FreeStyleProject project = TestUtil.configure(
                    r.createFreeStyleProject(), "docker", "test -f /.dockerenv && echo \"in container as $NODE_NAME\"");

            FreeStyleBuild build = r.buildAndAssertSuccess(project);

            String builtOn = build.getBuiltOnStr();
            r.assertLogContains("in container as " + builtOn, build);
            await().atMost(Duration.ofMinutes(2)).until(() -> r.jenkins.getNode(builtOn) == null);
            // The destroy command runs once the node is gone. Until it has succeeded, the agent is listed here.
            await().atMost(Duration.ofMinutes(2))
                    .until(
                            () -> ExtensionList.lookupSingleton(OrphanedInstances.class)
                                    .getRows(),
                            empty());
            return builtOn;
        });

        assertThat(docker.provisioned(), contains(agent));
        assertThat(docker.destroyed(), contains(agent));
        assertThat(docker.containers(), empty());
    }
}
