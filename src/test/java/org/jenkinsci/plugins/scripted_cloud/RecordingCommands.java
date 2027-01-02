package org.jenkinsci.plugins.scripted_cloud;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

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

    /** Adds the agent's name to the list returned by {@link #provisioned}. */
    String recordProvision() {
        return record("provisioned", "$JENKINS_AGENT_NAME");
    }

    /** Adds the agent's name to the list returned by {@link #destroyed}. */
    String recordDestroy() {
        return record("destroyed", "$JENKINS_AGENT_NAME");
    }

    /**
     * Has a command append a line to the agent's own file in a directory. Commands for several agents run at once, and
     * on Windows all but one of them would fail to open a file that they shared.
     */
    protected String record(String directory, String line) {
        try {
            Files.createDirectories(dir.resolve(directory));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Script.append(line, dir.resolve(directory).resolve("$JENKINS_AGENT_NAME"));
    }

    /** Names of the agents that the provision command has been run for, in order. */
    List<String> provisioned() {
        return recorded("provisioned");
    }

    /** Names of the agents that the destroy command has been run for, in order. */
    List<String> destroyed() {
        return recorded("destroyed");
    }

    /** The lines of all files in a directory, beginning with the file that was written to first. */
    private List<String> recorded(String directory) {
        try {
            List<String> lines = new ArrayList<>();
            for (Path file : files(directory)) {
                lines.addAll(Files.readAllLines(file));
            }
            return lines;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The files of a directory, if it exists, in the order in which they were last written to. */
    protected List<Path> files(String directory) throws IOException {
        if (!Files.exists(dir.resolve(directory))) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir.resolve(directory))) {
            return files.sorted(Comparator.comparingLong(file -> file.toFile().lastModified()))
                    .toList();
        }
    }
}
