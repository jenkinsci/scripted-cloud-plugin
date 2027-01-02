package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.Extension;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.util.LogTaskListener;
import hudson.util.ProcessTree;
import hudson.util.StreamTaskListener;
import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.NodeListener;
import jenkins.util.SystemProperties;

/**
 * Runs the destroy command for the records that no agent stands for any more.
 *
 * <p>This is how every agent is destroyed, with the destroy command that its template has at the time. When the node
 * of an agent is removed, for whatever reason, its record is dealt with {@linkplain #collectSoon at once}. The
 * periodic run picks up the rest: records whose destroy command failed, and records that Jenkins did not get to before
 * it stopped. In each of these cases the instance may still exist, and nothing else would ever remove it.
 */
@Extension
public class GarbageCollection extends AsyncPeriodicWork {

    private static final Logger LOGGER = Logger.getLogger(GarbageCollection.class.getName());

    /** In seconds. */
    private static final long RECURRENCE_PERIOD = SystemProperties.getLong(
            GarbageCollection.class.getName() + ".recurrencePeriod", TimeUnit.MINUTES.toSeconds(5));

    public GarbageCollection() {
        super("Garbage collection of orphaned Scripted Cloud agents");
    }

    @Override
    public long getRecurrencePeriod() {
        return TimeUnit.SECONDS.toMillis(RECURRENCE_PERIOD);
    }

    @Override
    protected Level getNormalLoggingLevel() {
        return Level.FINE;
    }

    @Override
    protected void execute(@NonNull TaskListener listener) throws InterruptedException {
        for (String name : AgentStateDirectory.get().records().keySet()) {
            collect(name, listener);
        }
    }

    /**
     * Deals with the record of an agent in the background, so that the caller does not have to wait for the destroy
     * command.
     */
    static void collectSoon(@NonNull String name) {
        // This thread pool runs its tasks as SYSTEM.
        Computer.threadPoolForRemoting.submit(() -> {
            try {
                collect(name, new LogTaskListener(LOGGER, Level.FINE));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Destroys what the record of an agent stands for, unless the agent still exists: runs the destroy command of the
     * template that the record names, and removes the record and the agent's directory if the command succeeds. This
     * returns at once if there is no record, or if another thread is running a command for the agent.
     *
     * <p>If the instance cannot be destroyed, the reason is written to the record, where
     * {@link OrphanedInstances} finds it. The system log only gets a warning when the reason is a new one, because the
     * destroy command is run again every few minutes for as long as it takes.
     */
    static void collect(@NonNull String name, @NonNull TaskListener listener) throws InterruptedException {
        AgentStateDirectory state = AgentStateDirectory.get();
        if (Jenkins.get().getNode(name) instanceof ScriptedCloudAgent || !state.tryClaim(name)) {
            // The record is dealt with once the node is gone. If the agent is claimed, either its destroy command is
            // already running, or its provision command is still being stopped, in which case the launcher calls again.
            return;
        }
        try {
            AgentStateDirectory.Record record = state.get(name);
            if (record == null) {
                return;
            }
            Transcript transcript = new Transcript(listener);
            String failure;
            Throwable cause = null;
            try (StreamTaskListener commandListener = transcript.listener()) {
                failure = destroy(state, name, record, commandListener);
            } catch (IOException e) {
                failure = Messages.GarbageCollection_destroyError(name, e.getMessage());
                cause = e instanceof AbortException ? null : e;
            }
            if (failure == null) {
                return;
            }
            listener.error(failure);
            if (!failure.equals(record.lastFailure())) {
                // No agent is left whose log could show the output of the command.
                LOGGER.log(Level.WARNING, (failure + "\n" + transcript).stripTrailing(), cause);
                try {
                    state.write(name, record.failed(failure));
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, e, () -> "Could not update the record of " + name);
                }
            }
        } catch (RuntimeException e) {
            // One record that cannot be dealt with must not keep the periodic task from the others, and the thread pool
            // would keep the exception for a caller that never asks for it.
            LOGGER.log(Level.WARNING, e, () -> "Could not deal with the record of " + name);
        } finally {
            state.release(name);
        }
    }

    /**
     * @return why the instance could not be destroyed, or {@code null} if it has been destroyed and nothing is
     *     kept for the agent any more
     */
    @CheckForNull
    private static String destroy(
            AgentStateDirectory state, String name, AgentStateDirectory.Record record, TaskListener listener)
            throws IOException, InterruptedException {
        String cookie = record.provisionCookie();
        if (cookie != null) {
            // The provision command was stopped, or was left behind by a Jenkins process that was killed or that
            // restarted in place. Whatever is left of it would go on to create things after the destroy command has
            // run, so it is killed first, the way core kills what is left of a build.
            ProcessTree.get().killAll(Map.of(ScriptedCloudLauncher.COOKIE_VARIABLE, cookie));
        }
        ScriptedCloud cloud = ScriptedCloud.get(record.cloud());
        ScriptedCloudAgentTemplate template = cloud == null ? null : cloud.getTemplate(record.template());
        if (template == null) {
            // The destroy command is run once a template of that name is back.
            return Messages.GarbageCollection_templateGone(name, record.cloud(), record.template());
        }
        if (!template.getDestroyCommand().isEmpty()) {
            // The directory is missing if Jenkins stopped between writing the record and creating it.
            File dir = state.createDirectory(name);
            listener.getLogger().println(Messages.GarbageCollection_destroying(name));
            try (BoundCredentials bound = BoundCredentials.bind(template.getCredentials(), null)) {
                int exitCode = bound.run(
                        template.getDestroyCommand(),
                        cloud.environment(template, name),
                        dir,
                        template.getCommandTimeout(),
                        listener,
                        () -> false);
                if (exitCode != 0) {
                    return Messages.GarbageCollection_destroyFailed(name, exitCode);
                }
            }
        }
        state.delete(name);
        return null;
    }

    /** Has the record of an agent dealt with as soon as its node is removed, whoever removes it. */
    @Extension
    public static class NodeRemoved extends NodeListener {

        @Override
        protected void onDeleted(@NonNull Node node) {
            if (node instanceof ScriptedCloudAgent) {
                collectSoon(node.getNodeName());
            }
        }
    }
}
