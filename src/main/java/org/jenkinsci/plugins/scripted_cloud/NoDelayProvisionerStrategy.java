package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Label;
import hudson.model.LoadStatistics;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.queue.QueueListener;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.NodeProvisioner;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import jenkins.util.Timer;

/**
 * A {@link NodeProvisioner.Strategy} that provisions an agent as soon as a task enters the queue. An agent runs only
 * one build, so there is no point in waiting for another agent to become free.
 *
 * <p>Clouds are asked in the order in which they are configured, and each cloud is asked for whatever the clouds
 * before it had no room for. Agents that have connected while their provision command is still running count as
 * capacity.
 */
@Extension(ordinal = 100)
public class NoDelayProvisionerStrategy extends NodeProvisioner.Strategy {

    private static final Logger LOGGER = Logger.getLogger(NoDelayProvisionerStrategy.class.getName());
    private static final boolean DISABLE_NODELAY_PROVISING =
            SystemProperties.getBoolean("org.jenkinsci.plugins.scripted_cloud.disableNoDelayProvisioning");

    @Override
    public NodeProvisioner.StrategyDecision apply(NodeProvisioner.StrategyState strategyState) {
        if (DISABLE_NODELAY_PROVISING) {
            LOGGER.log(Level.FINE, "Provisioning not complete, NoDelayProvisionerStrategy is disabled");
            return NodeProvisioner.StrategyDecision.CONSULT_REMAINING_STRATEGIES;
        }

        final Label label = strategyState.getLabel();

        LoadStatistics.LoadStatisticsSnapshot snapshot = strategyState.getSnapshot();
        int availableCapacity = snapshot.getAvailableExecutors() // live executors
                + snapshot.getConnectingExecutors() // executors present but not yet connected
                + strategyState
                        .getPlannedCapacitySnapshot() // capacity added by previous strategies from previous rounds
                + strategyState.getAdditionalPlannedCapacity() // capacity added by previous strategies _this round_
                + miscounted(label); // what the snapshot gets wrong about agents of this plugin
        int previousCapacity = availableCapacity;
        // The snapshot also counts builds that have already been given an executor, so the demand is capped at the
        // number of builds that are still waiting.
        int currentDemand = Math.min(snapshot.getQueueLength(), countWaiting(label));
        LOGGER.log(
                Level.FINE, "Available capacity={0}, currentDemand={1}", new Object[] {availableCapacity, currentDemand
                });
        if (availableCapacity < currentDemand) {
            searchClouds:
            for (Cloud cloud : Jenkins.get().clouds) {
                // The state includes what the previous cloud planned.
                Cloud.CloudState cloudState = new Cloud.CloudState(label, strategyState.getAdditionalPlannedCapacity());
                int workloadToProvision = currentDemand - availableCapacity;
                if (!(cloud instanceof ScriptedCloud)) continue;
                if (!cloud.canProvision(cloudState)) continue;
                for (CloudProvisioningListener cl : CloudProvisioningListener.all()) {
                    if (cl.canProvision(cloud, cloudState, workloadToProvision) != null) {
                        continue searchClouds;
                    }
                }

                Collection<NodeProvisioner.PlannedNode> plannedNodes = cloud.provision(cloudState, workloadToProvision);
                LOGGER.log(Level.FINE, "Planned {0} new nodes", plannedNodes.size());
                fireOnStarted(cloud, strategyState.getLabel(), plannedNodes);
                strategyState.recordPendingLaunches(plannedNodes);
                availableCapacity += plannedNodes.size();
                LOGGER.log(Level.FINE, "After provisioning, available capacity={0}, currentDemand={1}", new Object[] {
                    availableCapacity, currentDemand
                });
                if (availableCapacity >= currentDemand) break;
            }
        }
        if (availableCapacity > previousCapacity) {
            LOGGER.log(Level.FINE, "Suggesting NodeProvisioner review");
            Timer.get().schedule(provisionerFor(label)::suggestReviewNow, 1L, TimeUnit.SECONDS);
        }
        if (availableCapacity >= currentDemand) {
            LOGGER.log(Level.FINE, "Provisioning completed");
            return NodeProvisioner.StrategyDecision.PROVISIONING_COMPLETED;
        } else {
            LOGGER.log(Level.FINE, "Provisioning not complete, consulting remaining strategies");
            return NodeProvisioner.StrategyDecision.CONSULT_REMAINING_STRATEGIES;
        }
    }

    private static NodeProvisioner provisionerFor(@CheckForNull Label label) {
        return label == null ? Jenkins.get().unlabeledNodeProvisioner : label.nodeProvisioner;
    }

    /**
     * How many executors the builds for a label are waiting for. The load statistics also count builds that have been
     * given an executor and are about to begin on it, although that executor no longer counts as free. This count is
     * taken after the snapshot, so a build that is given an executor in between is left out. At worst, one agent too
     * few is requested until the next review.
     *
     * <p>Builds that Jenkins does not start because it is preparing to shut down are left out as well. An agent for
     * such a build would only sit idle, and would not get the build after the restart either.
     */
    static int countWaiting(@CheckForNull Label label) {
        return (int) Jenkins.get().getQueue().getBuildableItems().stream()
                .filter(item -> !item.isPending() && !Queue.isBlockedByShutdown(item.task))
                .flatMap(item -> item.task.getSubTasks().stream()
                        .filter(subTask -> Objects.equals(label, item.getAssignedLabelFor(subTask))))
                .count();
    }

    /**
     * How many executors the snapshot fails to count. It leaves out agents that are online but do not accept tasks yet,
     * and without those, another agent would be provisioned for a build that already has one on its way.
     */
    private static int miscounted(@CheckForNull Label label) {
        int executors = 0;
        for (Node node : label == null ? Jenkins.get().getNodes() : label.getNodes()) {
            if (node instanceof ScriptedCloudAgent agent && (label != null || agent.getMode() == Node.Mode.NORMAL)) {
                if (agent.isConnectedWhileLaunching()) {
                    executors += agent.getNumExecutors();
                }
            }
        }
        return executors;
    }

    private static void fireOnStarted(
            final Cloud cloud, final Label label, final Collection<NodeProvisioner.PlannedNode> plannedNodes) {
        for (CloudProvisioningListener cl : CloudProvisioningListener.all()) {
            try {
                cl.onStarted(cloud, label, plannedNodes);
            } catch (Error e) {
                throw e;
            } catch (Throwable e) {
                LOGGER.log(
                        Level.SEVERE,
                        "Unexpected uncaught exception encountered while "
                                + "processing onStarted() listener call in " + cl + " for label "
                                + label,
                        e);
            }
        }
    }

    /** Asks the node provisioner for a review as soon as a task enters the queue. */
    @Extension
    public static class FastProvisioning extends QueueListener {

        @Override
        public void onEnterBuildable(Queue.BuildableItem item) {
            if (DISABLE_NODELAY_PROVISING) {
                return;
            }
            final Jenkins jenkins = Jenkins.get();
            final Label label = item.getAssignedLabel();
            for (Cloud cloud : jenkins.clouds) {
                if (cloud instanceof ScriptedCloud && cloud.canProvision(new Cloud.CloudState(label, 0))) {
                    NodeProvisioner provisioner = provisionerFor(label);
                    // The queue tells its listeners of a build before it lists that build, and a review in between
                    // would find nothing to provision for. The queue holds its lock until it has done both.
                    Computer.threadPoolForRemoting.execute(() -> Queue.withLock(provisioner::suggestReviewNow));
                    break;
                }
            }
        }
    }
}
