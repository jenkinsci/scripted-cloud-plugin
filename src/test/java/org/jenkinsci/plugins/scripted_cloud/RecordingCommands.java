package org.jenkinsci.plugins.scripted_cloud;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Base of commands for a {@link ScriptedCloudAgentTemplate} that record the agents they were run for, so tests can tell
 * exactly what was provisioned and destroyed.
 */
abstract class RecordingCommands {

    protected final Path dir;

    /**
     * @param dir where the commands record what they did
     */
    RecordingCommands(Path dir) {
        this.dir = dir;
    }

    /** Appends the agent's name to the list returned by {@link #provisioned}. */
    String recordProvision() {
        return record("provisioned");
    }

    /** Appends the agent's name to the list returned by {@link #destroyed}. */
    String recordDestroy() {
        return record("destroyed");
    }

    private String record(String file) {
        return "echo \"$JENKINS_AGENT_NAME\" >> " + quote(dir.resolve(file)) + "\n";
    }

    /** Names of the agents that the provision command has been run for, in order. */
    List<String> provisioned() {
        return lines("provisioned");
    }

    /** Names of the agents that the destroy command has been run for, in order. */
    List<String> destroyed() {
        return lines("destroyed");
    }

    protected List<String> lines(String file) {
        Path path = dir.resolve(file);
        try {
            return Files.exists(path) ? Files.readAllLines(path) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String quote(Object path) {
        return "'" + path.toString().replace("'", "'\\''") + "'";
    }
}
