package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.model.Computer;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudComputer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;

/**
 * The computer of a {@link ScriptedCloudAgent}.
 *
 * <p>It holds the state of a launch in progress.
 */
public class ScriptedCloudComputer extends AbstractCloudComputer<ScriptedCloudAgent> implements TrackedItem {

    /** Whether a thread is launching the agent. */
    private final AtomicBoolean launching = new AtomicBoolean();

    /**
     * Whether the agent is going away, because it is being terminated or its node has been removed. A launch in
     * progress checks this a few times a second and gives up once it is set.
     */
    private volatile boolean cancelled;

    public ScriptedCloudComputer(ScriptedCloudAgent agent) {
        super(agent);
    }

    /** The ID of the agent, or {@code null} once its node is gone. */
    @Nullable
    @Override
    public ProvisioningActivity.Id getId() {
        ScriptedCloudAgent agent = getNode();
        return agent == null ? null : agent.getId();
    }

    /**
     * Marks the agent as being launched by the calling thread.
     *
     * @return {@code false} if another thread is already launching the agent, or if the agent is going away. The
     *     caller must then do nothing. Otherwise it must call {@link #endLaunch} when it is done.
     */
    boolean beginLaunch() {
        return !cancelled && launching.compareAndSet(false, true);
    }

    /** Ends the launch that {@link #beginLaunch} began. */
    void endLaunch() {
        launching.set(false);
    }

    boolean isLaunching() {
        return launching.get();
    }

    /** Tells a launch that is in progress to stop, and keeps any other from starting. This method does not wait. */
    void cancelLaunch() {
        cancelled = true;
    }

    boolean isCancelled() {
        return cancelled;
    }

    /** Jenkins calls this once the node is gone, however it was removed. */
    @Override
    protected void onRemoved() {
        cancelLaunch();
        super.onRemoved();
    }

    /** An agent is only launched once. After that, it reconnects by itself. */
    @Override
    public boolean isLaunchSupported() {
        ScriptedCloudAgent agent = getNode();
        return agent != null && !agent.isLaunched();
    }

    /**
     * Denies {@link Computer#CONFIGURE} to everyone, because the configuration of an agent is that of its template at
     * the time the agent was provisioned. The configuration page can still be viewed.
     */
    @NonNull
    @Override
    public ACL getACL() {
        ACL base = super.getACL();
        return ACL.lambda2((authentication, permission) ->
                !Computer.CONFIGURE.equals(permission) && base.hasPermission2(authentication, permission));
    }
}
