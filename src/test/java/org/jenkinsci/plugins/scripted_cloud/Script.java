package org.jenkinsci.plugins.scripted_cloud;

import hudson.Functions;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Parts of commands, as batch on Windows and for a POSIX shell elsewhere. Each part is a number of whole lines, so parts
 * can be put together by concatenation.
 *
 * <p>Texts and paths refer to environment variables as {@code $NAME} on either platform.
 */
final class Script {

    /** Batch has no blocks that a label could be local to. */
    private static final AtomicInteger LABELS = new AtomicInteger();

    private Script() {}

    /** Picks the variant for the platform that the test runs on. */
    static String of(String shell, String batch) {
        return Functions.isWindows() ? batch : shell;
    }

    /** Prints a line. */
    static String echo(String text) {
        return of("echo \"" + text + "\"\n", "@echo " + batchVariables(text) + "\n");
    }

    /** Appends a line to a file. */
    static String append(String text, Path file) {
        // With the redirection at the end, batch would take a digit before it for the number of a stream.
        return of(
                "echo \"" + text + "\" >> " + quote(file) + "\n",
                "@>>" + quote(file) + " echo " + batchVariables(text) + "\n");
    }

    /** Creates an empty file. */
    static String touch(Path file) {
        return of("touch " + quote(file) + "\n", "@type nul >" + quote(file) + "\n");
    }

    static String sleep(int seconds) {
        // Batch has "timeout", which fails when there is no console. Pings are a second apart.
        return of("sleep " + seconds + "\n", "@ping -n " + (seconds + 1) + " 127.0.0.1 >nul\n");
    }

    /** Waits until the test creates a file. */
    static String waitFor(Path file) {
        String label = "wait" + LABELS.incrementAndGet();
        return of(
                "while [ ! -f " + quote(file) + " ]; do sleep 0.2; done\n",
                ":" + label + "\n@if not exist " + quote(file) + " (ping -n 2 127.0.0.1 >nul & goto " + label + ")\n");
    }

    /** Does something only for as long as a file does not exist. */
    static String unlessExists(Path file, String script) {
        String label = "skip" + LABELS.incrementAndGet();
        return of(
                "if [ ! -f " + quote(file) + " ]; then\n" + script + "fi\n",
                "@if exist " + quote(file) + " goto " + label + "\n" + script + ":" + label + "\n");
    }

    /** Does something only the first time that the script runs, which a file keeps track of. */
    static String once(Path marker, String script) {
        return unlessExists(marker, touch(marker) + script);
    }

    /** Writes the process ID of the shell to a file. Batch has no way to tell it. */
    static String writePid(Path file) {
        return "echo $$ > " + quote(file) + "\n";
    }

    static String quote(Path path) {
        return "\"" + of(path.toString(), batchVariables(path.toString())) + "\"";
    }

    private static String batchVariables(String text) {
        return text.replace("%", "%%").replaceAll("\\$(\\w+)", "%$1%");
    }
}
