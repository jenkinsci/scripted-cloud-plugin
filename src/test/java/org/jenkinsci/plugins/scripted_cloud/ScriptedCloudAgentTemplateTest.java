package org.jenkinsci.plugins.scripted_cloud;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jvnet.hudson.test.JenkinsMatchers.hasKind;

import hudson.model.Failure;
import hudson.model.Label;
import hudson.model.Node;
import hudson.util.FormValidation;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

class ScriptedCloudAgentTemplateTest {

    @Test
    void defaults() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate(" linux ");
        assertEquals("linux", template.getName());
        assertEquals("", template.getLabelString());
        assertEquals(Node.Mode.EXCLUSIVE, template.getMode());
        assertEquals("/home/jenkins/agent", template.getRemoteFS());
        assertNull(template.getInstanceCap());
        assertEquals(Integer.MAX_VALUE, template.getEffectiveInstanceCap());
        assertEquals(600, template.getCommandTimeout());
        assertEquals(300, template.getConnectTimeout());
        assertTrue(template.getNodeProperties().isEmpty());
        assertTrue(template.getCredentials().isEmpty());
    }

    /** As from configuration as code, which does not go through the form. */
    @Test
    void rejectsValuesThatCannotWork() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        template.setInstanceCap(3);
        Failure e = assertThrows(Failure.class, () -> template.setInstanceCap(-1));
        assertThat(e.getMessage(), containsString("instance cap of agent template linux must not be negative"));
        e = assertThrows(Failure.class, () -> template.setCommandTimeout(0));
        assertThat(e.getMessage(), containsString("timeouts of agent template linux must be greater than zero"));
        assertThrows(Failure.class, () -> template.setConnectTimeout(-5));
        assertEquals(3, template.getInstanceCap(), "unchanged");
        assertEquals(600, template.getCommandTimeout());
        assertEquals(300, template.getConnectTimeout());
        template.setInstanceCap(null);
        assertNull(template.getInstanceCap());
    }

    @Test
    void usesDefaultsForValuesThatAreNotGiven() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        template.setRemoteFS(" ");
        template.setMode(null);
        template.setNodeProperties(null);
        assertEquals("/home/jenkins/agent", template.getRemoteFS());
        assertEquals(Node.Mode.EXCLUSIVE, template.getMode());
        assertTrue(template.getNodeProperties().isEmpty());
    }

    @Test
    void templateRejectsVariablesThatCannotWork() {
        ScriptedCloudAgentTemplate other = new ScriptedCloudAgentTemplate("vm");
        assertThat(other.getCredentials(), empty());
        other.setCredentials(TestUtil.bindings(" TOKEN ", " api-token "));
        assertEquals("TOKEN", other.getCredentials().get(0).getVariable());
        assertEquals("api-token", other.getCredentials().get(0).getCredentialsId());

        Failure e =
                assertThrows(Failure.class, () -> other.setCredentials(TestUtil.bindings("TOKEN", "a", "token", "b")));
        assertThat(e.getMessage(), containsString("More than one credential of template vm"));
        for (String variable : List.of("", "1ST", "MY-TOKEN", "JENKINS_SECRET", "Jenkins_Url", "A B")) {
            assertThrows(Failure.class, () -> other.setCredentials(TestUtil.bindings(variable, "a")), variable);
        }
        assertEquals(1, other.getCredentials().size(), "unchanged");
        other.setCredentials(null);
        assertThat(other.getCredentials(), empty());
    }

    /** An agent that is being launched counts as idle, and must not be destroyed for it. */
    @Test
    void agentsAreKeptForAsLongAsLaunchMayTake() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        assertEquals(16, template.getRetentionTimeout());
        template.setCommandTimeout(30);
        template.setConnectTimeout(31);
        assertEquals(3, template.getRetentionTimeout());
        template.setCommandTimeout(Integer.MAX_VALUE);
        template.setConnectTimeout(Integer.MAX_VALUE);
        assertEquals(71582790, template.getRetentionTimeout());
    }

    @Test
    @WithJenkins
    void labelsFollowLabelString(JenkinsRule r) {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        assertThat(template.getLabelSet(), empty());
        assertFalse(template.matches(Label.get("linux")));

        template.setLabelString("linux docker");
        assertThat(template.getLabelSet(), contains(r.jenkins.getLabelAtom("docker"), r.jenkins.getLabelAtom("linux")));
        assertTrue(template.matches(Label.get("linux&&docker")));

        template.setLabelString("windows");
        assertFalse(template.matches(Label.get("linux")));
        assertTrue(template.matches(Label.get("windows")));
    }

    @Test
    void storesCommandsWithUnixLineEnds() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        template.setProvisionCommand("docker run \\\r\n  image\r\n");
        template.setDestroyCommand(null);
        assertEquals("docker run \\\n  image", template.getProvisionCommand());
        assertEquals("", template.getDestroyCommand());
    }

    @Test
    @WithJenkins
    void matchesLabelExpressions(JenkinsRule r) {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        template.setLabelString("linux docker");
        assertTrue(template.matches(Label.get("linux")));
        assertTrue(template.matches(Label.get("docker")));
        assertTrue(template.matches(Label.parseExpression("linux && docker")));
        assertTrue(template.matches(Label.parseExpression("linux || windows")));
        assertTrue(template.matches(Label.parseExpression("!windows")));
        assertFalse(template.matches(Label.get("windows")));
        assertFalse(template.matches(Label.parseExpression("linux && windows")));
    }

    @Test
    @WithJenkins
    void servesBuildsWithoutLabelOnlyInNormalMode(JenkinsRule r) {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("linux");
        template.setLabelString("linux");
        assertFalse(template.matches(null));
        template.setMode(Node.Mode.NORMAL);
        assertTrue(template.matches(null));
        assertTrue(template.matches(Label.get("linux")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"linux", "a", "linux-arm64", "0", "a-b-c", "x1"})
    void acceptsNamesThatAreSafeResourceNames(String name) {
        assertThat(ScriptedCloudAgentTemplate.DescriptorImpl.checkName(name), hasKind(FormValidation.Kind.OK));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "Linux",
                "linux_arm",
                "-linux",
                "linux-",
                "a b",
                "a/b",
                "..",
                "a;rm -rf",
                "$(id)",
                "a\nb",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            })
    void rejectsOtherNames(String name) {
        assertThat(ScriptedCloudAgentTemplate.DescriptorImpl.checkName(name), hasKind(FormValidation.Kind.ERROR));
        Failure e = assertThrows(Failure.class, () -> new ScriptedCloudAgentTemplate(name));
        assertThat(e.getMessage(), containsString("Agent templates cannot be named"));
    }

    @Test
    @WithJenkins
    void validatesForm(JenkinsRule r) {
        ScriptedCloudAgentTemplate.DescriptorImpl descriptor =
                r.jenkins.getDescriptorByType(ScriptedCloudAgentTemplate.DescriptorImpl.class);
        assertThat(descriptor.doCheckName("linux"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckName("Linux"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckLabelString("", "EXCLUSIVE"), hasKind(FormValidation.Kind.WARNING));
        assertThat(descriptor.doCheckLabelString("", "NORMAL"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckLabelString("linux", "EXCLUSIVE"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckRemoteFS(""), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckInstanceCap("0"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckInstanceCap(""), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckInstanceCap("-1"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckInstanceCap("many"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckProvisionCommand(" "), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckProvisionCommand("true"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckDestroyCommand(""), hasKind(FormValidation.Kind.WARNING));
        assertThat(descriptor.doCheckDestroyCommand("true"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckCommandTimeout("0"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckCommandTimeout("60"), hasKind(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckConnectTimeout("0"), hasKind(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckConnectTimeout("60"), hasKind(FormValidation.Kind.OK));
    }
}
