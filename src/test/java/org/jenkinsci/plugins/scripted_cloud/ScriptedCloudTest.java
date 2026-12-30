package org.jenkinsci.plugins.scripted_cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.Functions;
import hudson.model.FreeStyleProject;
import hudson.model.Node;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.RetentionStrategy;
import hudson.util.FormValidation;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlRadioButtonInput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ScriptedCloudTest {

    @TempDir
    private Path tmp;

    private JenkinsRule j;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void createAndReconfigureCloud() throws Exception {
        HtmlForm form = startWizard("cloud/new", "test", "scriptedCloud");
        form.getInputByName("_.startScriptFile").setValue("start");
        form.getInputByName("_.stopScriptFile").setValue("stop");
        j.submit(form);
        assertCloud();

        j.submit(j.createWebClient()
                .goTo(j.jenkins.clouds.get(0).getUrl() + "configure")
                .getFormByName("config"));
        assertCloud();
    }

    @Test
    void cloudNameIsValidated() throws Exception {
        scriptedCloud cloud = new scriptedCloud("test", null, "start", "stop");
        j.jenkins.clouds.add(cloud);
        HtmlForm form = j.createWebClient().goTo("cloud/test/configure").getFormByName("config");
        String checkUrl = form.getInputByName("_.name").getAttribute("checkUrl");
        assertTrue(checkUrl.endsWith("/checkName"), checkUrl);

        scriptedCloud.DescriptorImpl descriptor = (scriptedCloud.DescriptorImpl) cloud.getDescriptor();
        assertEquals(FormValidation.Kind.OK, descriptor.doCheckName("test").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckName("a/b").kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckName(" ").kind);
    }

    @Test
    void createAgent() throws Exception {
        j.jenkins.clouds.add(new scriptedCloud("cloud", null, "exit 0", "exit 0"));
        HtmlForm form = startWizard("computer/new", "agent", "scriptedCloudSlave");
        form.getSelectByName("cloudName").setSelectedAttribute("cloud", true);
        form.getInputByName("_.vmName").setValue("vm");
        form.getInputByName("_.remoteFS").setValue(tmp.toString());
        j.submit(form);

        scriptedCloudSlave agent = (scriptedCloudSlave) j.jenkins.getNode("agent");
        assertNotNull(agent);
        assertEquals("cloud", agent.getCloudName());
        assertEquals("vm", agent.getVmName());
        assertEquals(1, agent.getNumExecutors());
        assertNotNull(agent.getDelegateLauncher());
    }

    @Test
    void reconfigureAndReloadAgent() throws Exception {
        j.jenkins.clouds.add(new scriptedCloud("cloud", null, "exit 0", "exit 0"));
        scriptedCloudSlave agent = agent(new JNLPLauncher(), new RetentionStrategy.Always());
        j.jenkins.addNode(agent);
        j.createWebClient().goTo("computer/agent/");
        assertAgent(agent, j.configRoundtrip(agent));

        j.jenkins.reload();
        assertAgent(agent, (scriptedCloudSlave) j.jenkins.getNode("agent"));
    }

    @Test
    void scriptsRunAroundBuild() throws Exception {
        Path log = tmp.resolve("log");
        String script = Functions.isWindows()
                ? "echo %SCVM_ACTION% %SCVM_NAME% %SCVM_STOPACTION% %SCVM_FORCESTART%>> \"" + log + "\""
                : "echo $SCVM_ACTION $SCVM_NAME $SCVM_STOPACTION $SCVM_FORCESTART >> '" + log + "'";
        j.jenkins.clouds.add(new scriptedCloud("other", null, "exit 1", "exit 1"));
        j.jenkins.clouds.add(new scriptedCloud("cloud", null, script, script));
        // Without a retention strategy, the agent is not started again after the build stops it.
        scriptedCloudSlave agent = agent(j.createComputerLauncher(null), RetentionStrategy.NOOP);
        j.jenkins.addNode(agent);
        j.waitOnline(agent);
        FreeStyleProject project = j.createFreeStyleProject();
        project.setAssignedNode(agent);
        j.buildAndAssertSuccess(project);

        scriptedCloudSlaveComputer computer = (scriptedCloudSlaveComputer) agent.toComputer();
        while (!computer.stopped()) {
            Thread.sleep(100);
        }
        assertEquals(List.of("start vm shutdown yes", "stop vm shutdown yes"), Files.readAllLines(log));
    }

    @Test
    void scriptIsLoggedVerbatim() {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        scriptedCloud.Log(new StreamTaskListener(log, StandardCharsets.UTF_8), "echo %SCVM_ACTION% %SCVM_NAME%");
        assertEquals("echo %SCVM_ACTION% %SCVM_NAME%\n", log.toString(StandardCharsets.UTF_8));
    }

    /** Completes the first page of the "New cloud" or "New node" wizard. */
    private HtmlForm startWizard(String url, String name, String type) throws Exception {
        HtmlForm form = j.createWebClient().goTo(url).getFormByName("createItem");
        form.getInputByName("name").setValue(name);
        for (HtmlElement radio : form.getElementsByAttribute("input", "type", "radio")) {
            if (radio.getAttribute("value").endsWith(type)) {
                ((HtmlRadioButtonInput) radio).setChecked(true);
            }
        }
        return ((HtmlPage) j.submit(form)).getFormByName("config");
    }

    private scriptedCloudSlave agent(ComputerLauncher launcher, RetentionStrategy<?> retentionStrategy)
            throws Exception {
        return new scriptedCloudSlave(
                "agent",
                "description",
                tmp.resolve("agent").toString(),
                "1",
                Node.Mode.EXCLUSIVE,
                "label",
                launcher,
                retentionStrategy,
                List.of(),
                "cloud",
                "vm",
                "platform",
                "group",
                "extra",
                true,
                "snapshot",
                "Shutdown");
    }

    private void assertCloud() throws Exception {
        assertEquals(1, j.jenkins.clouds.size());
        j.assertEqualDataBoundBeans(new scriptedCloud("test", null, "start", "stop"), j.jenkins.clouds.get(0));
    }

    private void assertAgent(scriptedCloudSlave expected, scriptedCloudSlave actual) throws Exception {
        assertNotSame(expected, actual);
        j.assertEqualBeans(
                expected,
                actual,
                "nodeDescription,remoteFS,numExecutors,mode,labelString,cloudName,vmName,vmPlatform,vmGroup,"
                        + "vmExtraParams,snapName,idleOption,forceLaunch");
        assertInstanceOf(JNLPLauncher.class, actual.getDelegateLauncher());
        assertInstanceOf(RetentionStrategy.Always.class, actual.getRetentionStrategy());
    }
}
