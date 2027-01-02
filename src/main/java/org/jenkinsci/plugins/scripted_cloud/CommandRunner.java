package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.CloseProofOutputStream;
import hudson.Functions;
import hudson.Proc;
import hudson.Util;
import hudson.model.TaskListener;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.jenkinsci.plugins.credentialsbinding.masking.SecretPatterns;

/**
 * Runs an administrator-defined command on the controller.
 *
 * <p>The command text is written to a script file and run with {@code sh -e} (or with the interpreter named in its
 * first line if that starts with {@code #!}), or with {@code cmd /c call} on Windows. The script is never run with
 * {@code -x}, so values passed through the environment are not echoed.
 */
final class CommandRunner {

    /** How often to check whether a running command has ended or has been cancelled. */
    private static final long POLL_MILLIS = 250;

    private CommandRunner() {}

    /**
     * Runs a command to completion.
     *
     * @param command the script text
     * @param env variables added to the environment of the controller process
     * @param dir working directory, which must exist
     * @param timeoutSeconds after this long the command is killed together with every process it started, as core
     *     kills the processes of a build
     * @param listener receives the combined standard output and standard error
     * @param secrets what to replace with {@code ****} in the output, if anything; see
     *     {@link BoundCredentials#pattern}
     * @param cancelled checked a few times a second while the command runs; once it returns {@code true}, the command
     *     is killed together with every process it started
     * @return the exit code
     * @throws AbortException if the command timed out or was cancelled
     * @throws IOException if the command could not be started, or if its script could not be deleted afterwards
     * @throws InterruptedException if the calling thread was interrupted; the command has been killed
     */
    static int run(
            @NonNull String command,
            @NonNull Map<String, String> env,
            @NonNull File dir,
            int timeoutSeconds,
            @NonNull TaskListener listener,
            @CheckForNull Pattern secrets,
            @NonNull BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        boolean windows = Functions.isWindows();
        File script = File.createTempFile(".command", windows ? ".cmd" : ".sh", dir);
        try (Closeable cleanup = () -> Files.deleteIfExists(script.toPath())) {
            List<String> cmd;
            if (windows) {
                String text = command.replace("\r\n", "\n").replace("\n", "\r\n");
                CharsetEncoder ascii = StandardCharsets.US_ASCII.newEncoder();
                if (!ascii.canEncode(text) || !env.values().stream().allMatch(ascii::canEncode)) {
                    // cmd.exe reads batch files in the console code page, which is only UTF-8 if the script says so.
                    // It also prints variables in that code page, and secrets are not searched for in it.
                    text = "@chcp 65001 >NUL\r\n" + text;
                }
                Files.writeString(script.toPath(), text, StandardCharsets.UTF_8);
                cmd = List.of("cmd.exe", "/c", "call", script.getAbsolutePath());
            } else {
                String text = command.replace("\r\n", "\n");
                Files.writeString(script.toPath(), Util.ensureEndsWith(text, "\n"), StandardCharsets.UTF_8);
                String interpreter = text.startsWith("#!")
                        ? text.lines().findFirst().orElseThrow().substring(2).strip()
                        : "";
                if (interpreter.isEmpty()) {
                    cmd = List.of("sh", "-e", script.getAbsolutePath());
                } else {
                    // This is what the kernel would do with such a file. Executing the file itself so soon after
                    // writing it fails with "Text file busy" if another thread has started a process in the meantime.
                    cmd = new ArrayList<>(List.of(interpreter.split("[ \t]+", 2)));
                    cmd.add(script.getAbsolutePath());
                }
            }
            // The command gets the environment of the controller as well. This map treats names as the platform does.
            Map<String, String> all = new ProcessBuilder().environment();
            all.putAll(env);
            // The listener outlives the command, so it must stay open.
            OutputStream log = new CloseProofOutputStream(listener.getLogger());
            try (OutputStream out = secrets == null
                    ? log
                    : new SecretPatterns.MaskingOutputStream(log, () -> secrets, StandardCharsets.UTF_8.name())) {
                Proc proc = new Proc.LocalProc(cmd.toArray(String[]::new), Util.mapToEnv(all), null, out, dir);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
                try {
                    while (proc.isAlive()) {
                        if (cancelled.getAsBoolean()) {
                            throw new AbortException("Command was cancelled");
                        }
                        if (System.nanoTime() - deadline >= 0) {
                            throw new AbortException("Command timed out after " + timeoutSeconds + " seconds");
                        }
                        Thread.sleep(POLL_MILLIS);
                    }
                    return proc.join();
                } catch (AbortException | InterruptedException e) {
                    proc.kill();
                    throw e;
                }
            }
        }
    }
}
