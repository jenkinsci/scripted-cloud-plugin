package org.jenkinsci.plugins.scripted_cloud;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.Launcher;
import hudson.model.TaskListener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Commands for a {@link ScriptedCloudAgentTemplate} that run each agent in a container, which is the example that the
 * README leads with.
 *
 * <p>Containers use the network of the host, because the Jenkins under test listens on localhost only. Each test
 * labels its containers with its own ID, so tests do not see each other's containers and leftovers can be removed.
 */
final class Docker extends RecordingCommands {

    /** Built from {@code agent-image/Dockerfile}. */
    static final String IMAGE = "scripted-cloud-plugin-test-agent";

    private static final String LABEL = "scripted-cloud-test";

    private static boolean imageBuilt;

    private final String testId;

    /**
     * @param testId identifies the containers of one test
     * @param dir where the commands record what they did
     */
    Docker(String testId, Path dir) {
        super(dir);
        this.testId = testId.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /** Skips the calling test unless containers can be run and can reach the Jenkins under test. */
    static void assumeDocker() {
        assumeTrue(
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux"),
                "Containers reach Jenkins over the host network, which needs Linux");
        try {
            run("docker", "version");
        } catch (RuntimeException e) {
            assumeTrue(false, "Docker is not available: " + e.getMessage());
        }
    }

    /** Builds the agent image, once per JVM. */
    static synchronized void buildImage() throws IOException {
        if (imageBuilt) {
            return;
        }
        Path context = Files.createTempDirectory("agent-image");
        try (InputStream dockerfile = Docker.class.getResourceAsStream("agent-image/Dockerfile")) {
            Files.copy(dockerfile, context.resolve("Dockerfile"), StandardCopyOption.REPLACE_EXISTING);
        }
        run("docker", "build", "--tag", IMAGE, context.toString());
        imageBuilt = true;
    }

    /** A template with the label {@code docker} whose agents connect over TCP. */
    ScriptedCloudAgentTemplate template() {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate("docker");
        template.setLabelString("docker");
        template.setProvisionCommand(provisionCommand(IMAGE, ""));
        template.setDestroyCommand(destroyCommand());
        template.setCommandTimeout(120);
        template.setConnectTimeout(120);
        return template;
    }

    /**
     * @param options further options for {@code docker run}
     */
    String provisionCommand(String image, String options) {
        return recordProvision()
                + "docker run --detach --pull never --network host --name \"$JENKINS_AGENT_NAME\" --label " + LABEL
                + "=" + testId + " \\\n"
                + "  --env JENKINS_URL --env JENKINS_AGENT_NAME --env JENKINS_SECRET --env JENKINS_AGENT_WORKDIR "
                + options + " \\\n"
                + "  " + image + "\n";
    }

    String destroyCommand() {
        return recordDestroy() + "docker rm --force --volumes \"$JENKINS_AGENT_NAME\"\n";
    }

    /** Names of the containers of this test that exist, running or not. */
    List<String> containers() {
        String output =
                run("docker", "ps", "--all", "--filter", "label=" + LABEL + "=" + testId, "--format", "{{.Names}}");
        return output.isBlank() ? List.of() : List.of(output.strip().split("\\s+"));
    }

    void removeContainers() {
        List<String> containers = containers();
        if (!containers.isEmpty()) {
            List<String> command = new ArrayList<>(List.of("docker", "rm", "--force", "--volumes"));
            command.addAll(containers);
            run(command.toArray(String[]::new));
        }
    }

    /**
     * Runs a command to completion.
     *
     * @return its output
     * @throws IllegalStateException if it does not exit with 0
     */
    static String run(String... command) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        String text = String.join(" ", command);
        try {
            int exitCode = new Launcher.LocalLauncher(TaskListener.NULL)
                    .launch()
                    .cmds(command)
                    .stdout(output)
                    .quiet(true)
                    .start()
                    .joinWithTimeout(5, TimeUnit.MINUTES, TaskListener.NULL);
            if (exitCode != 0) {
                throw new IllegalStateException(
                        text + " exited with " + exitCode + ": " + output.toString(StandardCharsets.UTF_8));
            }
            return output.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(text + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
