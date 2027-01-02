package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.Node;
import hudson.slaves.NodeProvisioner;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;

/**
 * Knows every {@link ScriptedCloudAgent} that may count against an instance cap or against demand: the agents that
 * are Jenkins nodes, and the agents that {@link ScriptedCloud#provision} has handed out but that are not nodes yet.
 *
 * <p>A planned agent is held through its {@link NodeProvisioner.PlannedNode}. Its reservation ends when Jenkins
 * reports the planned node as {@linkplain NodeProvisioner.PlannedNode#spent() spent}, by which time the agent is a node
 * if it is ever going to be one.
 *
 * <p>Agents are counted and planned while holding the monitor of this object, so that concurrent provisioning rounds
 * for different labels cannot both take the last free slot.
 */
@Extension
public class InFlightAgents {

    private final Set<Planned> planned = new HashSet<>();

    @NonNull
    static InFlightAgents get() {
        return ExtensionList.lookupSingleton(InFlightAgents.class);
    }

    /** Reserves a slot for a newly created agent. The caller must hold the monitor of this object. */
    @NonNull
    NodeProvisioner.PlannedNode plan(@NonNull ScriptedCloudAgent agent) {
        assert Thread.holdsLock(this);
        Planned plannedNode = new Planned(agent);
        planned.add(plannedNode);
        return plannedNode;
    }

    /**
     * All agents of all scripted clouds, by name: first the nodes, then the planned agents that are not nodes yet. A
     * caller that acts on the result must hold the monitor of this object, or the result may be out of date by the
     * time it acts.
     */
    @NonNull
    synchronized Map<String, ScriptedCloudAgent> agents() {
        Map<String, ScriptedCloudAgent> agents = new LinkedHashMap<>();
        for (Node node : Jenkins.get().getNodes()) {
            if (node instanceof ScriptedCloudAgent agent) {
                agents.put(agent.getNodeName(), agent);
            }
        }
        for (Planned plannedNode : planned) {
            agents.putIfAbsent(plannedNode.agent.getNodeName(), plannedNode.agent);
        }
        return agents;
    }

    private final class Planned extends TrackedPlannedNode {

        private final ScriptedCloudAgent agent;

        Planned(ScriptedCloudAgent agent) {
            super(agent.getId(), agent.getNumExecutors(), CompletableFuture.completedFuture(agent));
            this.agent = agent;
        }

        @Override
        public void spent() {
            synchronized (InFlightAgents.this) {
                planned.remove(this);
            }
        }

        @Override
        public String toString() {
            return "Planned[" + displayName + "]";
        }
    }
}
