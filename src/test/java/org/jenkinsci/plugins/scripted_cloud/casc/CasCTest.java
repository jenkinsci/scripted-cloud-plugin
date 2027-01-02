package org.jenkinsci.plugins.scripted_cloud.casc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Node;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import io.jenkins.plugins.casc.misc.junit.jupiter.AbstractRoundTripTest;
import java.util.List;
import org.jenkinsci.plugins.scripted_cloud.ScriptedCloud;
import org.jenkinsci.plugins.scripted_cloud.ScriptedCloudAgentTemplate;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class CasCTest extends AbstractRoundTripTest {

    @Override
    protected void assertConfiguredAsExpected(JenkinsRule r, String configContent) {
        List<ScriptedCloud> clouds = r.jenkins.clouds.getAll(ScriptedCloud.class);
        assertEquals(1, clouds.size());
        ScriptedCloud cloud = clouds.get(0);
        assertEquals("docker", cloud.name);
        assertEquals(4, cloud.getInstanceCap());
        assertEquals(2, cloud.getTemplates().size());

        ScriptedCloudAgentTemplate linux = cloud.getTemplates().get(0);
        assertEquals("linux", linux.getName());
        assertEquals("linux docker", linux.getLabelString());
        assertEquals(Node.Mode.NORMAL, linux.getMode());
        assertEquals("/work", linux.getRemoteFS());
        assertEquals(2, linux.getInstanceCap());
        assertEquals(120, linux.getCommandTimeout());
        assertEquals(90, linux.getConnectTimeout());
        assertEquals("""
                docker run -d --name "$JENKINS_AGENT_NAME" \\
                  -e JENKINS_URL -e JENKINS_AGENT_NAME -e JENKINS_SECRET -e JENKINS_AGENT_WORKDIR \\
                  jenkins/inbound-agent""".stripIndent(), linux.getProvisionCommand());
        assertEquals("docker rm -f \"$JENKINS_AGENT_NAME\"", linux.getDestroyCommand());
        assertEquals(1, linux.getNodeProperties().size());
        EnvironmentVariablesNodeProperty env = assertInstanceOf(
                EnvironmentVariablesNodeProperty.class,
                linux.getNodeProperties().get(0));
        assertEquals("bar", env.getEnvVars().get("FOO"));
        assertEquals(2, linux.getCredentials().size());
        assertEquals("REGISTRY", linux.getCredentials().get(0).getVariable());
        assertEquals("registry-login", linux.getCredentials().get(0).getCredentialsId());
        assertEquals("HV", linux.getCredentials().get(1).getVariable());
        assertEquals("hypervisor-ssh", linux.getCredentials().get(1).getCredentialsId());

        ScriptedCloudAgentTemplate minimal = cloud.getTemplates().get(1);
        assertEquals("minimal", minimal.getName());
        assertEquals("minimal", minimal.getLabelString());
        assertEquals(Node.Mode.EXCLUSIVE, minimal.getMode());
        assertEquals("/home/jenkins/agent", minimal.getRemoteFS());
        assertNull(minimal.getInstanceCap());
        assertEquals("./create-vm.sh", minimal.getProvisionCommand());
        assertEquals("", minimal.getDestroyCommand());
        assertTrue(minimal.getNodeProperties().isEmpty());
        assertTrue(minimal.getCredentials().isEmpty());

        assertNull(r.jenkins.clouds.getByName("other"));
    }

    @Override
    protected String stringInLogExpected() {
        return "ScriptedCloud";
    }
}
