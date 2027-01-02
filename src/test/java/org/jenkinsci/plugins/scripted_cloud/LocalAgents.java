package org.jenkinsci.plugins.scripted_cloud;

import hudson.remoting.Launcher;
import hudson.remoting.Which;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jvnet.hudson.test.fixtures.InboundAgentFixture;

/**
 * Stands in for a cloud, whose machines are inbound agents that run as processes on this machine.
 *
 * <p>As with a real cloud, the commands only ask for a machine to be started or stopped, which they do by writing to a
 * file. This class does the rest, so the commands need nothing that is hard to do in batch.
 */
final class LocalAgents extends RecordingCommands implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(LocalAgents.class.getName());

    private static final String START = "start";
    private static final String STOP = "stop";

    private final InboundAgentFixture machines = new InboundAgentFixture();

    /** Names of the agents whose machine has been started and not been stopped. */
    private final Set<String> started = new HashSet<>();

    private final ScheduledExecutorService cloud = Executors.newSingleThreadScheduledExecutor();

    LocalAgents(Path dir) {
        super(dir);
        cloud.scheduleWithFixedDelay(this::handleRequests, 0, 100, TimeUnit.MILLISECONDS);
    }

    /** A template whose agents carry the given labels. */
    ScriptedCloudAgentTemplate template(String name, String labels) {
        ScriptedCloudAgentTemplate template = new ScriptedCloudAgentTemplate(name);
        template.setLabelString(labels);
        template.setRemoteFS(dir.resolve("fs").toString());
        template.setProvisionCommand(provisionCommand());
        template.setDestroyCommand(destroyCommand());
        template.setCommandTimeout(60);
        template.setConnectTimeout(60);
        return template;
    }

    /** Starts an agent that exits when it loses its connection. */
    String provisionCommand() {
        return recordProvision() + startAgent();
    }

    /** Records the agent, and starts it once the test has created a file. */
    String provisionCommandAfter(Path release) {
        return recordProvision() + Script.waitFor(release) + startAgent();
    }

    /** Starts an agent that reconnects when it loses its connection, as a real agent does. */
    String reconnectingProvisionCommand() {
        return recordProvision() + startAgent("");
    }

    /** Has the agent's machine started. The agent exits when it loses its connection. */
    String startAgent() {
        return startAgent(" -noReconnect");
    }

    private String startAgent(String options) {
        return record(START, "$JENKINS_URL $JENKINS_SECRET" + options);
    }

    /** Adds the agent's name to the list returned by {@link #destroyed} and has its machine stopped, if any. */
    String destroyCommand() {
        return recordDestroy() + record(STOP, "now");
    }

    /** Creates a file when it begins, and does not destroy the agent until the test has created another. */
    String slowDestroyCommand(Path started, Path release) {
        return Script.touch(started) + Script.waitFor(release) + destroyCommand();
    }

    /** A path that commands can use to coordinate with the test. */
    Path file(String name) {
        return dir.resolve(name);
    }

    /** Whether a command has asked for the agent's machine to be started. */
    boolean isRequested(String agent) {
        return Files.exists(dir.resolve(START).resolve(agent));
    }

    /** Whether the agent's process is running, be it connected or not. */
    synchronized boolean isAlive(String agent) {
        return started.contains(agent) && machines.isAlive(agent);
    }

    private synchronized void handleRequests() {
        try {
            for (Path request : files(START)) {
                String agent = request.getFileName().toString();
                if (Files.exists(dir.resolve(STOP).resolve(agent))) {
                    if (started.remove(agent)) {
                        machines.stop(agent);
                    }
                } else if (!started.contains(agent)) {
                    String line = Files.readString(request);
                    if (line.endsWith("\n")) { // otherwise the command is still writing it
                        start(agent, List.of(line.trim().split(" ")));
                        started.add(agent);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // Thrown on, it would end the handling of requests.
            LOGGER.log(Level.WARNING, "Failed to handle requests; trying again", e);
        }
    }

    private void start(String agent, List<String> request) throws IOException {
        Path workDir = dir.resolve("remoting").resolve(agent);
        Files.createDirectories(workDir);
        List<String> options = new ArrayList<>(List.of("-workDir", workDir.toString()));
        options.addAll(request.subList(2, request.size()));
        machines.start(
                new InboundAgentFixture.AgentArguments(
                        Which.jarFile(Launcher.class), request.get(0), agent, request.get(1), 1, options),
                InboundAgentFixture.Options.newBuilder().name(agent).webSocket().build(),
                false);
    }

    /** Stops whatever machines are left. */
    @Override
    public void close() {
        // Waits for a request that is being handled.
        cloud.close();
        machines.tearDown();
    }
}
