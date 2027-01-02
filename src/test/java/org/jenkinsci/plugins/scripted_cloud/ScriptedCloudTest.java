package org.jenkinsci.plugins.scripted_cloud;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.jenkinsci.plugins.scripted_cloud.TestUtil.template;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jvnet.hudson.test.JenkinsMatchers.hasKind;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.model.Computer;
import hudson.model.Failure;
import hudson.model.Label;
import hudson.model.Node;
import hudson.slaves.Cloud;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.slaves.NodeProvisioner;
import hudson.util.FormValidation;
import hudson.util.Secret;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.htmlunit.Page;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.durabletask.executors.OnceRetentionStrategy;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ScriptedCloudTest {

    private JenkinsRule r;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        r = rule;
    }

    @Test
    void defaults() {
        ScriptedCloud cloud = new ScriptedCloud("test");
        assertEquals("test", cloud.name);
        assertEquals(100, cloud.getInstanceCap());
        assertThat(cloud.getTemplates(), empty());
        assertFalse(cloud.canProvision(new Cloud.CloudState(null, 0)));
    }

    @Test
    void configRoundTrip() throws Exception {
        ScriptedCloud cloud = new ScriptedCloud("test");
        cloud.setInstanceCap(7);
        ScriptedCloudAgentTemplate linux = new ScriptedCloudAgentTemplate("linux");
        linux.setLabelString("linux docker");
        linux.setMode(Node.Mode.NORMAL);
        linux.setRemoteFS("/work");
        linux.setInstanceCap(3);
        linux.setProvisionCommand("docker run -d --name \"$JENKINS_AGENT_NAME\" \\\n  image");
        linux.setDestroyCommand("docker rm -f \"$JENKINS_AGENT_NAME\"");
        linux.setCommandTimeout(120);
        linux.setConnectTimeout(90);
        linux.setNodeProperties(List.of(
                new EnvironmentVariablesNodeProperty(new EnvironmentVariablesNodeProperty.Entry("FOO", "bar"))));
        // One that exists and one that does not: the form must not drop what it cannot show.
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(
                        CredentialsScope.SYSTEM, "api-token", null, Secret.fromString("s3cr3t")));
        linux.setCredentials(TestUtil.bindings("TOKEN", "api-token", "HV", "hypervisor-ssh"));
        ScriptedCloudAgentTemplate defaults = new ScriptedCloudAgentTemplate("defaults");
        defaults.setLabelString("defaults");
        defaults.setProvisionCommand("./create-vm.sh");
        cloud.setTemplates(List.of(linux, defaults));
        r.jenkins.clouds.add(cloud);
        String before = Jenkins.XSTREAM2.toXML(new ArrayList<>(cloud.getTemplates()));

        r.submit(r.createWebClient().goTo("cloud/test/configure").getFormByName("config"));

        ScriptedCloud after = ScriptedCloud.get("test");
        assertNotNull(after);
        assertNotSame(cloud, after);
        assertEquals(7, after.getInstanceCap());
        assertEquals(before, Jenkins.XSTREAM2.toXML(new ArrayList<>(after.getTemplates())));
        assertThat(before, containsString("<credentialsId>hypervisor-ssh</credentialsId>"));
        assertThat("saved as plain elements", before, not(containsString("ImmutableCollections")));
        assertThat(after.getTemplates().get(1).getCredentials(), empty());
        EnvironmentVariablesNodeProperty property = (EnvironmentVariablesNodeProperty)
                after.getTemplates().get(0).getNodeProperties().get(0);
        assertEquals(new EnvVars("FOO", "bar"), property.getEnvVars());
    }

    /**
     * For a template, zero and nothing at all mean opposite things, so the form must not take one for the other. A
     * cloud always has a cap.
     */
    @ParameterizedTest
    @CsvSource(
            value = {"0,0", "5,5", "100,NONE"},
            nullValues = "NONE")
    void instanceCapRoundTrip(int cloudCap, Integer templateCap) throws Exception {
        ScriptedCloud cloud = new ScriptedCloud("test");
        cloud.setInstanceCap(cloudCap);
        ScriptedCloudAgentTemplate template = template("linux", "linux");
        template.setInstanceCap(templateCap);
        cloud.setTemplates(List.of(template));
        r.jenkins.clouds.add(cloud);

        r.submit(r.createWebClient().goTo("cloud/test/configure").getFormByName("config"));

        ScriptedCloud after = ScriptedCloud.get("test");
        assertNotSame(cloud, after);
        assertEquals(cloudCap, after.getInstanceCap());
        assertEquals(templateCap, after.getTemplates().get(0).getInstanceCap());
    }

    @Test
    void createThroughUi() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        HtmlPage page = wc.goTo("cloud/new");
        var form = page.getFormByName("createItem");
        form.getInputByName("name").setValue("fresh");
        form.getInputsByName("mode").stream()
                .filter(input -> ScriptedCloud.class.getName().equals(input.getValue()))
                .findFirst()
                .orElseThrow()
                .click();
        HtmlPage configure = r.submit(form);
        r.submit(configure.getFormByName("config"));

        ScriptedCloud cloud = ScriptedCloud.get("fresh");
        assertNotNull(cloud);
        assertEquals(100, cloud.getInstanceCap());
        assertThat(cloud.getTemplates(), empty());
    }

    @Test
    void rejectsDuplicateAndInvalidTemplateNames() throws Exception {
        ScriptedCloud cloud = new ScriptedCloud("test");
        List<ScriptedCloudAgentTemplate> duplicates = List.of(template("same", "a"), template("same", "b"));
        // As from configuration as code.
        Failure failure = assertThrows(Failure.class, () -> cloud.setTemplates(duplicates));
        assertThat(failure.getMessage(), containsString("More than one agent template is named same"));
        assertThat(cloud.getTemplates(), empty());

        cloud.setTemplates(List.of(template("same", "a"), template("other", "b")));
        r.jenkins.clouds.add(cloud);
        JenkinsRule.WebClient wc = r.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        HtmlForm form = wc.goTo("cloud/test/configure").getFormByName("config");
        form.getInputByValue("other").setValue("same");
        Page page = r.submit(form);
        assertEquals(400, page.getWebResponse().getStatusCode());
        assertThat(
                page.getWebResponse().getContentAsString(),
                containsString("More than one agent template is named same"));
        assertNotNull(ScriptedCloud.get("test").getTemplate("other"), "nothing is saved");

        form = wc.goTo("cloud/test/configure").getFormByName("config");
        form.getInputByValue("other").setValue("Not Valid");
        page = r.submit(form);
        assertEquals(400, page.getWebResponse().getStatusCode());
        assertThat(page.getWebResponse().getContentAsString(), containsString("Agent templates cannot be named"));
        assertNotNull(ScriptedCloud.get("test").getTemplate("other"), "nothing is saved");
    }

    /** As from configuration as code, which does not go through the form. Nothing is corrected silently. */
    @Test
    void rejectsValuesThatCannotWork() {
        ScriptedCloud cloud = new ScriptedCloud("test");
        cloud.setInstanceCap(3);

        Failure failure = assertThrows(Failure.class, () -> cloud.setInstanceCap(-1));
        assertThat(failure.getMessage(), containsString("instance cap of cloud test must be a number"));
        assertThrows(Failure.class, () -> cloud.setInstanceCap(null));
        assertEquals(3, cloud.getInstanceCap(), "unchanged");

        ScriptedCloudAgentTemplate noCommand = new ScriptedCloudAgentTemplate("linux");
        noCommand.setProvisionCommand(" ");
        failure = assertThrows(Failure.class, () -> cloud.setTemplates(List.of(noCommand)));
        assertThat(failure.getMessage(), containsString("Agent template linux has no provision command"));
        assertThat(cloud.getTemplates(), empty());
    }

    @Test
    void choosesTemplatesByLabelAndMode() {
        ScriptedCloud cloud = new ScriptedCloud("test");
        ScriptedCloudAgentTemplate linux = template("linux", "linux docker");
        ScriptedCloudAgentTemplate anything = template("anything", "linux any");
        anything.setMode(Node.Mode.NORMAL);
        cloud.setTemplates(List.of(linux, anything));

        assertThat(cloud.getTemplatesFor(Label.get("linux")), contains(linux, anything));
        assertThat(cloud.getTemplatesFor(Label.get("docker")), contains(linux));
        assertThat(cloud.getTemplatesFor(Label.parseExpression("linux && any")), contains(anything));
        assertThat(cloud.getTemplatesFor(null), contains(anything));
        assertThat(cloud.getTemplatesFor(Label.get("windows")), empty());

        assertTrue(cloud.canProvision(new Cloud.CloudState(Label.get("docker"), 0)));
        assertTrue(cloud.canProvision(new Cloud.CloudState(null, 0)));
        assertFalse(cloud.canProvision(new Cloud.CloudState(Label.get("windows"), 0)));

        assertEquals(linux, cloud.getTemplate("linux"));
        assertNull(cloud.getTemplate("windows"));
        assertNull(cloud.getTemplate(null));
    }

    @Test
    void namesAgentsAfterTemplateAndCopiesItsSettings() throws Exception {
        r.jenkins.setNumExecutors(0);
        ScriptedCloud cloud = new ScriptedCloud("test");
        ScriptedCloudAgentTemplate template = template("linux-arm64", "arm");
        template.setMode(Node.Mode.NORMAL);
        template.setRemoteFS("/work");
        template.setNodeProperties(List.of(
                new EnvironmentVariablesNodeProperty(new EnvironmentVariablesNodeProperty.Entry("FOO", "bar"))));
        cloud.setTemplates(List.of(template));
        // Not added to Jenkins, so nothing provisions behind the back of this test.

        List<NodeProvisioner.PlannedNode> planned = new ArrayList<>(cloud.provision(new Cloud.CloudState(null, 0), 20));
        assertEquals(20, planned.size());
        Set<String> names = new HashSet<>();
        for (NodeProvisioner.PlannedNode plannedNode : planned) {
            assertTrue(plannedNode.future.isDone());
            assertEquals(1, plannedNode.numExecutors);
            ScriptedCloudAgent agent = (ScriptedCloudAgent) plannedNode.future.get();
            assertEquals(plannedNode.displayName, agent.getNodeName());
            assertThat(agent.getNodeName(), matchesPattern("linux-arm64-[bcdfghjklmnpqrstvwxz0-9]{5}"));
            assertTrue(names.add(agent.getNodeName()), "names are unique");
            assertEquals("test", agent.getCloudName());
            assertEquals("linux-arm64", agent.getTemplateName());
            assertEquals(1, agent.getNumExecutors());
            assertEquals("arm", agent.getLabelString());
            assertEquals(Node.Mode.NORMAL, agent.getMode());
            assertEquals("/work", agent.getRemoteFS());
            assertFalse(agent.isLaunched());
            assertInstanceOf(ScriptedCloudLauncher.class, agent.getLauncher());
            assertInstanceOf(OnceRetentionStrategy.class, agent.getRetentionStrategy());
            EnvironmentVariablesNodeProperty property =
                    agent.getNodeProperties().get(EnvironmentVariablesNodeProperty.class);
            assertEquals("bar", property.getEnvVars().get("FOO"));
        }
    }

    @Test
    void validatesForm() {
        ScriptedCloud.DescriptorImpl descriptor = r.jenkins.getDescriptorByType(ScriptedCloud.DescriptorImpl.class);
        assertThat(descriptor.doCheckInstanceCap("0"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckInstanceCap(""), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckInstanceCap("10"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckInstanceCap("-1"), hasKind(FormValidation.Kind.ERROR));
    }

    /**
     * Commands also run in requests, as when a user deletes an agent, and Jenkins takes its URL from the request if
     * none is configured. That is where the user's browser found Jenkins, not where agents find it.
     */
    @Test
    void urlForAgentsIsNotTakenFromRequest() throws Exception {
        ScriptedCloud cloud = new ScriptedCloud("test");
        ScriptedCloudAgentTemplate template = template("linux", "linux");
        assertEquals(
                r.getURL().toString(),
                cloud.environment(template, "linux-aaaaa").get("JENKINS_URL"));

        JenkinsLocationConfiguration.get().setUrl(null);
        r.executeOnServer(() -> {
            assertNotNull(r.jenkins.getRootUrl(), "in a request");
            AbortException e = assertThrows(AbortException.class, () -> cloud.environment(template, "linux-aaaaa"));
            assertThat(e.getMessage(), containsString("has no URL for agents to connect to"));
            return null;
        });
    }

    /** The commands run on the controller, so nobody short of an administrator may define them. */
    @Test
    void onlyAdministratorsConfigure() throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Computer.CREATE, Computer.CONFIGURE, Computer.DELETE, Computer.CONNECT)
                .everywhere()
                .to("operator"));
        ScriptedCloud cloud = new ScriptedCloud("test");
        cloud.setTemplates(List.of(template("linux", "linux")));
        r.jenkins.clouds.add(cloud);

        JenkinsRule.WebClient wc =
                r.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("operator");
        wc.assertFails("cloud/test/configure", 403);
        assertEquals(403, TestUtil.post(wc, "cloud/test/configSubmit"));
        assertEquals(403, TestUtil.post(wc, "cloud/test/doDelete"));
        assertEquals(403, TestUtil.post(wc, "cloud/doCreate?name=other&mode=" + ScriptedCloud.class.getName()));
        String templateDescriptor = "descriptorByName/" + ScriptedCloudAgentTemplate.class.getName();
        for (String check : List.of(
                "checkName",
                "checkLabelString",
                "checkRemoteFS",
                "checkInstanceCap",
                "checkProvisionCommand",
                "checkDestroyCommand",
                "checkCommandTimeout",
                "checkConnectTimeout")) {
            assertEquals(403, TestUtil.post(wc, templateDescriptor + "/" + check + "?value=x"), check);
        }
        String cloudDescriptor = "descriptorByName/" + ScriptedCloud.class.getName();
        assertEquals(403, TestUtil.post(wc, cloudDescriptor + "/checkInstanceCap?value=1"));
        assertEquals("exit 0", ScriptedCloud.get("test").getTemplates().get(0).getProvisionCommand());

        wc = r.createWebClient().login("admin");
        assertEquals(200, TestUtil.post(wc, templateDescriptor + "/checkName?value=linux"));
        r.submit(wc.goTo("cloud/test/configure").getFormByName("config"));
    }
}
