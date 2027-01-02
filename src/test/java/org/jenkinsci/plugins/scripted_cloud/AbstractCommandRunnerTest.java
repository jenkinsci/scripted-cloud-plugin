package org.jenkinsci.plugins.scripted_cloud;

import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.io.TempDir;

/** Runs commands in a temporary directory and keeps their output, with {@link #SECRET} masked. */
abstract class AbstractCommandRunnerTest {

    static final String SECRET = "0123456789abcdef0123456789abcdef";

    @TempDir
    File dir;

    final ByteArrayOutputStream output = new ByteArrayOutputStream();

    int run(String command, Map<String, String> env, int timeoutSeconds) throws Exception {
        return CommandRunner.run(
                command,
                env,
                dir,
                timeoutSeconds,
                new StreamTaskListener(output, StandardCharsets.UTF_8),
                Pattern.compile(Pattern.quote(SECRET)),
                () -> false);
    }

    String output() {
        return output.toString(StandardCharsets.UTF_8);
    }
}
