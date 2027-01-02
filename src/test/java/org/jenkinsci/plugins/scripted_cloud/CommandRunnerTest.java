package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.AbortException;
import java.io.Closeable;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

@DisabledOnOs(value = OS.WINDOWS, disabledReason = "The commands are shell scripts")
class CommandRunnerTest extends AbstractCommandRunnerTest {

    @Test
    void passesEnvironmentAndCapturesOutput() throws Exception {
        assertEquals(
                0,
                run("echo \"name=$JENKINS_AGENT_NAME\"\necho to-stderr >&2", Map.of("JENKINS_AGENT_NAME", "a-1"), 30));
        assertThat(output(), containsString("name=a-1"));
        assertThat(output(), containsString("to-stderr"));
    }

    @Test
    void inheritsEnvironmentOfController() throws Exception {
        assumeTrue(System.getenv("PATH") != null);
        assertEquals(0, run("echo \"path=$PATH\"", Map.of(), 30));
        assertThat(output(), containsString("path=" + System.getenv("PATH")));
    }

    @Test
    void passesEnvironmentLiterally() throws Exception {
        assertEquals(
                0,
                run(
                        """
                        echo "names=$probe_case,$PROBE_CASE"
                        echo "value=$LITERAL"
                        echo "empty=${EMPTY-unset}."
                        """,
                        Map.of("probe_case", "lower", "PROBE_CASE", "upper", "LITERAL", "$HOME/a-$$b", "EMPTY", ""),
                        30));
        assertThat(output(), containsString("names=lower,upper\n"));
        assertThat(output(), containsString("value=$HOME/a-$$b\n"));
        assertThat(output(), containsString("empty=.\n"));
    }

    @Test
    void runsInDirectoryWithDollarInItsName() throws Exception {
        dir = new File(dir, "a$HOME");
        Files.createDirectory(dir.toPath());
        assertEquals(0, run("echo reached", Map.of(), 30));
        assertThat(output(), containsString("reached"));
    }

    @Test
    void returnsExitCode() throws Exception {
        assertEquals(3, run("exit 3", Map.of(), 30));
    }

    @Test
    void stopsAtFirstFailingCommand() throws Exception {
        assertEquals(1, run("false\necho not-reached", Map.of(), 30));
        assertThat(output(), not(containsString("not-reached")));
    }

    @Test
    void runsInWorkingDirectoryAndLeavesNoScriptBehind() throws Exception {
        assertEquals(0, run("pwd\necho id-123 > instance-id", Map.of(), 30));
        assertThat(output(), containsString(dir.getCanonicalPath()));
        assertEquals(
                "id-123", Files.readString(dir.toPath().resolve("instance-id")).trim());
        assertEquals(1, dir.list().length, "only the file that the command wrote");
    }

    @Test
    void acceptsLineEndsOfBrowserForms() throws Exception {
        assertEquals(0, run("echo one\r\necho two\r\n", Map.of(), 30));
        assertThat(output(), containsString("one\n"));
        assertThat(output(), containsString("two\n"));
    }

    @Test
    void honoursShebang() throws Exception {
        // Under "sh -e" the failing command would end the script.
        assertEquals(0, run("#!/bin/sh\nfalse\necho reached", Map.of(), 30));
        assertThat(output(), containsString("reached"));
    }

    @Test
    void passesArgumentOfShebangToInterpreter() throws Exception {
        assertEquals(1, run("#! /bin/sh -e\nfalse\necho not-reached", Map.of(), 30));
        assertThat(output(), not(containsString("not-reached")));
    }

    /** Executing a file that was just written fails with "Text file busy" if another thread forks at the wrong moment. */
    @Test
    void runsScriptsWithShebangConcurrently() throws Exception {
        int threads = 16;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Void>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    for (int j = 0; j < 50; j++) {
                        assertEquals(0, run("#!/bin/sh\nexit 0", Map.of(), 30));
                    }
                    return null;
                }));
            }
            for (Future<Void> result : results) {
                result.get(5, TimeUnit.MINUTES);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void masksSecretAndDoesNotEchoCommands() throws Exception {
        assertEquals(
                0,
                run(
                        "echo \"secret is $JENKINS_SECRET.\"\nprintf 'no newline %s' \"$JENKINS_SECRET\"",
                        Map.of("JENKINS_SECRET", SECRET), 30));
        assertThat(output(), containsString("secret is ****."));
        assertThat(output(), containsString("no newline ****"));
        assertThat(output(), not(containsString(SECRET)));
        assertThat(output(), not(containsString("printf")));
    }

    @Test
    void timeoutKillsProcessTree() throws Exception {
        Path pidFile = dir.toPath().resolve("pid");
        long start = System.nanoTime();
        // The grandchild is what a provision command that hangs half way would leave behind.
        AbortException e = assertThrows(
                AbortException.class, () -> run("sh -c 'echo $$ > pid; exec sleep 300' &\nwait", Map.of(), 2));
        assertThat(e.getMessage(), containsString("timed out after 2 seconds"));
        assertThat(Duration.ofNanos(System.nanoTime() - start), lessThan(Duration.ofSeconds(60)));
        long pid = TestUtil.readPid(pidFile);
        await().atMost(Duration.ofSeconds(30)).until(() -> !TestUtil.isAlive(pid));
    }

    /** Without its parent, a process can only be found by its environment. */
    @Test
    @Timeout(60)
    void timeoutKillsProcessesWithoutParent() throws Exception {
        assertThrows(
                AbortException.class,
                () -> run("(sh -c 'echo $$ > pid; exec sleep 300' >/dev/null 2>&1 &)\nsleep 300", Map.of(), 2));
        long pid = TestUtil.readPid(dir.toPath().resolve("pid"));
        await().atMost(Duration.ofSeconds(30)).until(() -> !TestUtil.isAlive(pid));
    }

    @Test
    void succeedsAlthoughBackgroundProcessKeepsOutputOpen() throws Exception {
        Path pidFile = dir.toPath().resolve("pid");
        try (Closeable kill =
                () -> ProcessHandle.of(TestUtil.readPid(pidFile)).ifPresent(ProcessHandle::destroyForcibly)) {
            assertEquals(0, run("sleep 300 &\necho $! > pid\necho done", Map.of(), 3));
            assertThat(output(), containsString("done"));
            assertThat(output(), containsString("Process leaked file descriptors"));
        }
    }

    @Test
    void interruptKillsProcessTree() throws Exception {
        Path pidFile = dir.toPath().resolve("pid");
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                run("sh -c 'echo $$ > pid; exec sleep 300' &\nwait", Map.of(), 300);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        thread.start();
        await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(pidFile) && Files.size(pidFile) > 0);
        thread.interrupt();
        thread.join(30_000);
        assertFalse(thread.isAlive());
        assertInstanceOf(InterruptedException.class, thrown.get());
        long pid = TestUtil.readPid(pidFile);
        await().atMost(Duration.ofSeconds(30)).until(() -> !TestUtil.isAlive(pid));
    }
}
