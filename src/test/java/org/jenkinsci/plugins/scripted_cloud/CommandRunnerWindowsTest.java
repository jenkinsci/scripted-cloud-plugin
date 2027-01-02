package org.jenkinsci.plugins.scripted_cloud;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.AbortException;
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
