package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Extension;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.TaskListener;
import hudson.remoting.Engine;
import hudson.remoting.VirtualChannel;
import hudson.slaves.AbstractCloudSlave;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.security.MasterToSlaveCallable;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;
import org.jenkinsci.plugins.durabletask.executors.OnceRetentionStrategy;

/**
 * An agent provisioned by a {@link ScriptedCloud}, which runs one build and is then destroyed.
 *
 * <p>Nothing in here says what to run: an agent names its cloud and its template, and the commands are those of the
 * template. Which destroy command runs is decided by the agent's record; see {@link AgentStateDirectory}.
 */
public class ScriptedCloudAgent extends AbstractCloudSlave implements TrackedItem {

    private static final long serialVersionUID = 1L;

    private static final Logger LOGGER = Logger.getLogger(ScriptedCloudAgent.class.getName());

    /** How long to wait for an agent that is being removed to confirm that it will not reconnect. */
    private static final long STOP_RECONNECTING_TIMEOUT_SECONDS = 5;

    private final String cloudName;

    private final String templateName;

    /** Saved, so that the statistics of the agent carry on after a restart. */
    private final ProvisioningActivity.Id provisioningId;

    /**
     * Whether the agent has come online once. This is saved, because such an agent reconnects by itself after a
     * restart and must not be provisioned again.
     */
    private volatile boolean launched;

    ScriptedCloudAgent(@NonNull String name, @NonNull ScriptedCloud cloud, @NonNull ScriptedCloudAgentTemplate template)
            throws Descriptor.FormException, IOException {
        super(name, template.getRemoteFS(), new ScriptedCloudLauncher());
        this.cloudName = cloud.name;
        this.templateName = template.getName();
        this.provisioningId = new ProvisioningActivity.Id(cloud.name, template.getName(), name);
        setNodeDescription(Messages.ScriptedCloudAgent_description(cloud.name, template.getName()));
        setNumExecutors(1);
        setMode(template.getMode());
        setLabelString(template.getLabelString());
        setRetentionStrategy(new OnceRetentionStrategy(template.getRetentionTimeout()));
        setNodeProperties(template.getNodeProperties());
    }

    /** The name of the cloud that provisioned the agent. */
    public String getCloudName() {
        return cloudName;
    }

    /** The name of the template that the agent was provisioned from. */
    public String getTemplateName() {
        return templateName;
    }

    /** The ID under which the statistics know the agent, or {@code null} for a node that was submitted without one. */
    @Nullable
    @Override
    public ProvisioningActivity.Id getId() {
        return provisioningId;
    }

    /** Whether the agent has come online once. From then on it is left to reconnect by itself. */
    public boolean isLaunched() {
        return launched;
    }

    void setLaunched() {
        launched = true;
    }

    /**
     * An agent accepts tasks once its launch has succeeded. It may connect while its provision command is still
     * running, but it gets no build before the command has succeeded, because it is destroyed if the command fails.
     */
    @Override
    public boolean isAcceptingTasks() {
        return launched && super.isAcceptingTasks();
    }

    /**
     * Whether the agent has connected although its launch is not over. Jenkins does not count such an agent as
     * connecting, because it is online, nor as available, because it does not accept tasks.
     */
    boolean isConnectedWhileLaunching() {
        return toComputer() instanceof ScriptedCloudComputer computer && computer.isLaunching() && computer.isOnline();
    }

    @Override
    public ScriptedCloudComputer createComputer() {
        return new ScriptedCloudComputer(this);
    }

    /**
     * Stops the launch of the agent, if one is in progress, and tells a connected agent not to reconnect. Jenkins
     * removes the node right after this, and {@link GarbageCollection} then runs the destroy command in the background.
     */
    @Override
    protected void _terminate(TaskListener listener) throws InterruptedException {
        if (toComputer() instanceof ScriptedCloudComputer computer) {
            computer.cancelLaunch();
            VirtualChannel channel = computer.getChannel();
            if (channel != null) {
                // Jenkins closes the connection a moment before the node is gone, and an agent that was told nothing
                // reconnects in between. The agent has to load the class of the request over the same connection, so
                // this waits for the answer, as the Kubernetes plugin does.
                try {
                    channel.callAsync(new StopReconnecting()).get(STOP_RECONNECTING_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (IOException | ExecutionException | TimeoutException e) {
                    LOGGER.log(Level.FINE, e, () -> "Could not tell " + getNodeName() + " to stop reconnecting");
                }
            }
        }
    }

    /** Has the agent exit when it loses its connection. */
    private static final class StopReconnecting extends MasterToSlaveCallable<Void, RuntimeException> {

        private static final long serialVersionUID = 1L;

        @Override
        public Void call() {
            Engine engine = Engine.current();
            if (engine != null) {
                engine.setNoReconnect(true);
            }
            return null;
        }
    }

    /**
     * Saves the agent only while it is a node, and takes it off the disk again if it stops being one in the meantime.
     *
     * <p>Jenkins saves a new node only after it has created the computer, which starts the launch. A launch that fails
     * at once, as when a credential is missing, removes the node again, possibly before or while Jenkins saves it. If
     * the node is removed while it is being saved, saving fails for want of the directory, which is no error. If it is
     * removed just before, saving would bring it back at the next restart.
     */
    @Override
    public void save() throws IOException {
        Jenkins jenkins = Jenkins.get();
        if (jenkins.getNode(getNodeName()) != this) {
            // Jenkins has not been given this object yet, or no longer has it.
            return;
        }
        try {
            super.save();
        } catch (IOException e) {
            if (jenkins.getNode(getNodeName()) == this) {
                throw e;
            }
        }
        if (jenkins.getNode(getNodeName()) == null) {
            Util.deleteRecursive(getRootDir());
        }
    }

    @Extension
    public static class DescriptorImpl extends SlaveDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.ScriptedCloudAgent_displayName();
        }

        @Override
        public boolean isInstantiable() {
            return false;
        }
    }
}
