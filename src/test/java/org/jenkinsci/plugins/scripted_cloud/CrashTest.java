package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleProject;
import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/** What becomes of agents when the Jenkins process is killed, which leaves the commands that it started running. */
class CrashTest {

    @RegisterExtension
    private final RealJenkinsExtension jenkins = new RealJenkinsExtension();

    @TempDir
    private Path tmp;

    private LocalAgents commands;

    @BeforeEach
    void createCommands() {
        commands = new LocalAgents(tmp);
    }

    @AfterEach
    void closeCommands() {
        commands.close();
    }

    /** Otherwise the command would go on to create what the destroy command has already found not to exist. */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "A batch file cannot tell its process ID")
    void provisionCommandThatOutlivesJenkinsIsKilledBeforeDestroyCommandRuns() throws Throwable {
        Path pid = commands.file("provision-pid");
        Path release = commands.file("release");
        Path instance = commands.file("instance");
        String provisionCommand =
                commands.recordProvision() + Script.writePid(pid) + Script.waitFor(release) + Script.touch(instance);
        String destroyCommand = commands.recordDestroy() + "rm -f " + Script.quote(instance) + "\n";
        try (Closeable kill = () -> ProcessHandle.of(TestUtil.readPid(pid)).ifPresent(ProcessHandle::destroyForcibly)) {
            jenkins.startJenkins();
            jenkins.runRemotely(r -> {
                ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("local");
                template.setLabelString("local");
                template.setProvisionCommand(provisionCommand);
                template.setDestroyCommand(destroyCommand);
                TestUtil.addCloud(r, "test", template);
                TestUtil.configure(r.createFreeStyleProject("p"), "local").scheduleBuild2(0);
            });
            await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(pid) && Files.size(pid) > 0);
            String agent = commands.provisioned().get(0);

            jenkins.stopJenkinsForcibly();
            assertTrue(TestUtil.isAlive(TestUtil.readPid(pid)), "the provision command outlives Jenkins");
            Path record = jenkins.getHome().toPath().resolve("scripted-cloud").resolve(agent + ".xml");
            assertTrue(Files.exists(record), "the agent has a record");

            jenkins.startJenkins();
            // No new agent, whose provision command would only wait as well.
            jenkins.runRemotely(r -> {
                r.jenkins.getItemByFullName("p", FreeStyleProject.class).delete();
            });
            // From outside: the classes of the plugin are not accessible to a test in a Jenkins of its own.
            await().atMost(Duration.ofMinutes(2)).until(() -> !Files.exists(record));
            assertThat(commands.destroyed(), contains(agent));
            assertFalse(TestUtil.isAlive(TestUtil.readPid(pid)), "the provision command is dead");
            // Had it survived, it would create the instance now.
            Files.createFile(release);
            Thread.sleep(2000);
            assertFalse(Files.exists(instance), "nothing is created after the destroy command has run");
        }
    }
}
