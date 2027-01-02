package org.jenkinsci.plugins.scripted_cloud;

import hudson.remoting.Which;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * Commands for a {@link ScriptedCloudAgentTemplate} that stand in for a cloud: the provision command starts an inbound agent
 * as a process on this machine, and the destroy command kills it.
 *
 * <p>The commands are shell scripts, so tests that run them must skip Windows.
 */
final class LocalAgents extends RecordingCommands implements AutoCloseable {

    LocalAgents(Path dir) {
        super(dir);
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
        return recordProvision() + waitFor(release) + startAgent();
    }

    /** Starts an agent that reconnects when it loses its connection, as a real agent does. */
    String reconnectingProvisionCommand() {
        return recordProvision() + startAgent("");
    }

    /**
     * Starts the agent process in the background and remembers its process ID for the destroy command. The agent exits
     * when it loses its connection.
     */
    String startAgent() {
        return startAgent("-noReconnect");
    }

    private String startAgent(String options) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        File agentJar;
        try {
            agentJar = Which.jarFile(hudson.remoting.Launcher.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return quote(java) + " -jar " + quote(agentJar) + " -url \"$JENKINS_URL\" -name \"$JENKINS_AGENT_NAME\""
                + " -secret \"$JENKINS_SECRET\" -webSocket -workDir \"$PWD/remoting\" " + options
                + " > agent.log 2>&1 &\n"
                + "echo $! > pid\n"
                + "echo $! >> " + quote(dir.resolve("pids")) + "\n";
    }

    /** Appends the agent's name to the list returned by {@link #destroyed} and kills the agent process, if any. */
    String destroyCommand() {
        return recordDestroy() + "if [ -f pid ]; then kill \"$(cat pid)\" 2>/dev/null || true; fi\n";
    }

    /** Creates a file when it begins, and does not destroy the agent until the test has created another. */
    String slowDestroyCommand(Path started, Path release) {
        return "touch " + quote(started) + "\n" + waitFor(release) + destroyCommand();
    }

    /** A path that commands can use to coordinate with the test. */
    Path file(String name) {
        return dir.resolve(name);
    }

    /** Has a script wait until the test creates a file. */
    static String waitFor(Path file) {
        return "while [ ! -f " + quote(file) + " ]; do sleep 0.2; done\n";
    }

    /** Has a script do something only for as long as a file does not exist. */
    static String unlessExists(Path file, String script) {
        return "if [ ! -f " + quote(file) + " ]; then\n" + script + "fi\n";
    }

    /** Has a script do something only the first time that it runs, which a file keeps track of. */
    static String once(Path marker, String script) {
        return unlessExists(marker, "touch " + quote(marker) + "\n" + script);
    }

    /** Has a script write the ID of its shell to a file. */
    static String writePid(Path file) {
        return "echo $$ > " + quote(file) + "\n";
    }

    /** Kills whatever agent processes are left. */
    @Override
    public void close() {
        for (String pid : lines("pids")) {
            ProcessHandle.of(Long.parseLong(pid.trim())).ifPresent(ProcessHandle::destroyForcibly);
        }
    }
}
