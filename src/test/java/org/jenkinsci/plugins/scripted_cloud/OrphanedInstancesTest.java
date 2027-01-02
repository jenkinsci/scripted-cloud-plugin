package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.ExtensionList;
import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlAnchor;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "The commands are shell scripts")
class OrphanedInstancesTest extends AbstractLocalAgentsTest {

    private OrphanedInstances orphans;

    @BeforeEach
    void lookupOrphans() {
        orphans = ExtensionList.lookupSingleton(OrphanedInstances.class);
    }

    private OrphanedInstances.Row onlyRow() {
        List<OrphanedInstances.Row> rows = orphans.getRows();
        assertThat(rows, hasSize(1));
        return rows.get(0);
    }

    private String pageUrl() {
        return "manage/" + orphans.getUrlName() + "/";
    }

    private int post(JenkinsRule.WebClient wc, String action, String name) throws Exception {
        return TestUtil.post(wc, pageUrl() + action + "?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8));
    }

    @Test
    void pageIsLinkedFromManageJenkins() throws Exception {
        assertThat(orphans.getRows(), empty());

        HtmlPage manage = r.createWebClient().goTo("manage/");
        HtmlAnchor link = manage.getAnchorByHref(orphans.getUrlName());
        assertThat(link.asNormalizedText(), containsString("Scripted Cloud orphaned instances"));
        String page = ((HtmlPage) link.click()).asNormalizedText();

        assertThat(page, containsString("No orphaned instances"));
        assertThat(page, containsString("Jenkins retries cleanup every 5 min 0 sec"));
    }

    @Test
    void destroyCommandThatKeepsFailingIsListed() throws Exception {
        template.setDestroyCommand("echo cannot reach the cloud\nexit 3");
        TestUtil.createRecord("local-aaaaa", "test", template);
        assertNull(onlyRow().getFailure());

        TestUtil.collectGarbage();

        OrphanedInstances.Row row = onlyRow();
        assertEquals("local-aaaaa", row.getName());
        assertEquals("test", row.getCloud());
        assertEquals("local", row.getTemplate());
        assertThat(row.getFailure(), containsString("exited with code 3"));
    }

    /** As after a template was removed or renamed while it still had agents. */
    @Test
    void agentWhoseTemplateIsGoneIsListedUntilTemplateIsBack() throws Exception {
        TestUtil.createRecord("gone-aaaaa", "test", "gone");

        TestUtil.collectGarbage();

        assertThat(onlyRow().getFailure(), containsString("template gone of cloud test no longer exists"));
        assertThat(agents.destroyed(), empty());

        cloud.setTemplates(List.of(template, agents.template("gone", "gone")));
        TestUtil.collectGarbage();
        assertThat(agents.destroyed(), contains("gone-aaaaa"));
        assertThat(orphans.getRows(), empty());
    }

    @Test
    void pageIsForAdministrators() throws Exception {
        template.setDestroyCommand("exit 1");
        TestUtil.createRecord("local-aaaaa", "test", template);
        TestUtil.collectGarbage();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader"));

        String page = r.createWebClient().login("admin").goTo(pageUrl()).asNormalizedText();
        assertThat(page, containsString("local-aaaaa"));
        assertThat(page, containsString("exited with code 1"));
        assertThat(page, containsString("Retry now"));
        assertThat(page, containsString("Forget"));

        JenkinsRule.WebClient reader =
                r.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("reader");
        reader.assertFails(pageUrl(), 403);
        for (String action : List.of("retry", "forget")) {
            assertEquals(403, post(reader, action, "local-aaaaa"), action);
        }
        assertTrue(TestUtil.hasRecord("local-aaaaa"));
    }

    @Test
    void retryRunsDestroyCommandAtOnce() throws Exception {
        Path reachable = agents.file("reachable");
        template.setDestroyCommand(LocalAgents.unlessExists(reachable, "exit 1\n") + agents.destroyCommand());
        TestUtil.createRecord("local-aaaaa", "test", template);
        TestUtil.collectGarbage();
        assertThat(onlyRow().getFailure(), containsString("exited with code 1"));
        Files.createFile(reachable);

        HtmlPage page = r.createWebClient().goTo(pageUrl());
        HtmlElement button =
                page.getFormByName("retry-local-aaaaa").getOneHtmlElementByAttribute("button", "type", "submit");
        button.click();

        await().atMost(Duration.ofSeconds(60)).until(() -> agents.destroyed(), contains("local-aaaaa"));
        TestUtil.awaitDestroyed("local-aaaaa");
        assertThat(orphans.getRows(), empty());
    }

    @Test
    void forgetRemovesWhatIsKeptWithoutRunningDestroyCommand() throws Exception {
        template.setDestroyCommand("exit 1");
        File failing = TestUtil.createRecord("local-aaaaa", "test", template);
        Files.writeString(failing.toPath().resolve("instance-id"), "i-0123");
        TestUtil.collectGarbage();
        assertThat(orphans.getRows(), hasSize(1));

        assertEquals(200, post(r.createWebClient(), "forget", "local-aaaaa"));

        assertThat(TestUtil.recordNames(), empty());
        assertFalse(failing.exists());
        assertFalse(AgentStateDirectory.get().recordFile("local-aaaaa").exists());
        assertThat(agents.destroyed(), empty());
        assertThat(orphans.getRows(), empty());
    }

    @Test
    void actionsNeedPostAndTheNameOfAnAgentThatIsNotBusy() throws Exception {
        template.setDestroyCommand("exit 1");
        TestUtil.createRecord("local-aaaaa", "test", template);
        File other = new File(AgentStateDirectory.get().root(), "Not An Agent");
        assertTrue(other.mkdirs());
        JenkinsRule.WebClient wc = r.createWebClient().withThrowExceptionOnFailingStatusCode(false);

        for (String action : List.of("retry", "forget")) {
            wc.assertFails(pageUrl() + action + "?name=local-aaaaa", 405);
            assertEquals(400, post(wc, action, "Not An Agent"), action);
            assertEquals(400, post(wc, action, "../scripted-cloud"), action);
            assertEquals(400, post(wc, action, ""), action);
        }
        // As while a destroy command runs for the agent.
        assertTrue(AgentStateDirectory.get().tryClaim("local-aaaaa"));
        try {
            assertEquals(409, post(wc, "forget", "local-aaaaa"));
        } finally {
            AgentStateDirectory.get().release("local-aaaaa");
        }

        assertTrue(TestUtil.hasRecord("local-aaaaa"));
        assertTrue(other.isDirectory());
    }

    /** Its record is still needed to destroy the instance when the agent is removed. */
    @Test
    void agentThatExistsIsNeitherListedNorForgotten() throws Exception {
        String agent = TestUtil.addIdleAgent(r, "local-aaaaa", cloud, template);
        JenkinsRule.WebClient wc = r.createWebClient().withThrowExceptionOnFailingStatusCode(false);

        assertThat(orphans.getRows(), empty());
        assertEquals(409, post(wc, "forget", agent));
        assertEquals(200, post(wc, "retry", agent));

        assertTrue(TestUtil.hasRecord(agent));
        assertThat(agents.destroyed(), empty());
        TestUtil.agent(r, agent).terminate();
        TestUtil.awaitDestroyed(agent);
        assertThat(agents.destroyed(), contains(agent));
    }
}
