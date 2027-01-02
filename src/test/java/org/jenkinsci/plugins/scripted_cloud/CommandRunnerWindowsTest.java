package org.jenkinsci.plugins.scripted_cloud;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.AbortException;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@EnabledOnOs(value = OS.WINDOWS, disabledReason = "The commands are batch files")
class CommandRunnerWindowsTest extends AbstractCommandRunnerTest {

    @Test
    void runsBatchOnWindows() throws Exception {
        assertEquals(
                3,
                run(
                        "@echo name=%JENKINS_AGENT_NAME%\r\n@echo %CD%\n@exit /b 3",
                        Map.of("JENKINS_AGENT_NAME", "a-1"), 30));
        assertThat(output(), containsString("name=a-1"));
        assertThat(output(), containsString(dir.getCanonicalPath()));
    }

    @Test
    void runsBatchWithOtherThanAsciiCharactersOnWindows() throws Exception {
        assertEquals(0, run("@echo Gr\u00fc\u00dfe", Map.of(), 30));
        assertThat(output(), containsString("Gr\u00fc\u00dfe"));
    }

    @Test
    void inheritsEnvironmentOfControllerOnWindows() throws Exception {
        assertEquals(0, run("@echo root=%SystemRoot%", Map.of(), 30));
        assertThat(output(), containsString("root=" + System.getenv("SystemRoot")));
    }

    @Test
    void passesEnvironmentLiterallyOnWindows() throws Exception {
        assertEquals(0, run("@echo value=%LITERAL%.", Map.of("LITERAL", "%PATH%/a-%%b$c"), 30));
        assertThat(output(), containsString("value=%PATH%/a-%%b$c."));
    }

    @Test
    void runsInWorkingDirectoryAndLeavesNoScriptBehindOnWindows() throws Exception {
        assertEquals(0, run("@echo id-abc>instance-id", Map.of(), 30));
        assertEquals(
                "id-abc", Files.readString(dir.toPath().resolve("instance-id")).trim());
        assertEquals(1, dir.list().length, "only the file that the command wrote");
    }

    /** Unlike a shell, cmd.exe prints each command that does not begin with an at sign, with the variables replaced. */
    @Test
    void masksSecretAlsoInCommandsThatAreEchoedOnWindows() throws Exception {
        assertEquals(0, run("echo secret is %JENKINS_SECRET%.", Map.of("JENKINS_SECRET", SECRET), 30));
        assertThat(output(), containsString("echo secret is ****."));
        assertThat(output(), not(containsString(SECRET)));
    }

    /** Secrets are looked for in UTF-8. */
    @Test
    void printsVariablesWithOtherThanAsciiCharactersAsUtf8OnWindows() throws Exception {
        assertEquals(0, run("@echo %GREETING%", Map.of("GREETING", "Gr\u00fc\u00dfe"), 30));
        assertThat(output(), containsString("Gr\u00fc\u00dfe"));
    }

    @Test
    void timeoutKillsBatchOnWindows() throws Exception {
        AbortException e = assertThrows(AbortException.class, () -> run("ping -n 300 127.0.0.1 >NUL", Map.of(), 2));
        assertThat(e.getMessage(), containsString("timed out after 2 seconds"));
    }
}
