package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.model.ManagementLink;
import hudson.security.Permission;
import hudson.util.HttpResponses;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Shows administrators the agents that are gone but may have left an instance behind, and why.
 *
 * <p>{@link GarbageCollection} keeps running the destroy command for such an agent, so most of them go away by
 * themselves. An administrator can run the destroy command at once, or forget an agent whose instance has been
 * removed by hand.
 */
@Extension
public class OrphanedInstances extends ManagementLink {

    private static final Logger LOGGER = Logger.getLogger(OrphanedInstances.class.getName());

    @Override
    public String getIconFileName() {
        return "symbol-cloud";
    }

    @Override
    public String getDisplayName() {
        return Messages.OrphanedInstances_displayName();
    }

    @Override
    public String getDescription() {
        return Messages.OrphanedInstances_description();
    }

    @Override
    public String getUrlName() {
        return "scripted-cloud-orphaned-instances";
    }

    @NonNull
    @Override
    public Permission getRequiredPermission() {
        return Jenkins.ADMINISTER;
    }

    @NonNull
    @Override
    public Category getCategory() {
        return Category.TROUBLESHOOTING;
    }

    /** The records that no agent stands for, in alphabetical order. */
    @NonNull
    public List<Row> getRows() {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);
        List<Row> rows = new ArrayList<>();
        AgentStateDirectory.get().records().forEach((name, record) -> {
            if (!(jenkins.getNode(name) instanceof ScriptedCloudAgent)) {
                rows.add(new Row(name, record));
            }
        });
        return rows;
    }

    /** How often {@link GarbageCollection} runs. The page shows this. */
    @NonNull
    public String getRetryInterval() {
        return Util.getTimeSpanString(
                ExtensionList.lookupSingleton(GarbageCollection.class).getRecurrencePeriod());
    }

    /** Runs the destroy command for an agent now, in the background, rather than when {@link GarbageCollection} next runs. */
    @RequirePOST
    public HttpResponse doRetry(@QueryParameter String name) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        checkName(name);
        GarbageCollection.collectSoon(name);
        return HttpResponses.redirectToDot();
    }

    /**
     * Removes what is kept for an agent without running its destroy command. This is for an administrator who has
     * removed the instance by hand.
     */
    @RequirePOST
    public HttpResponse doForget(@QueryParameter String name) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        checkName(name);
        if (Jenkins.get().getNode(name) instanceof ScriptedCloudAgent) {
            // The record is still needed to destroy the instance when the agent is removed.
            throw HttpResponses.errorWithoutStack(409, Messages.OrphanedInstances_agentExists(name));
        }
        AgentStateDirectory state = AgentStateDirectory.get();
        if (!state.tryClaim(name)) {
            throw HttpResponses.errorWithoutStack(409, Messages.OrphanedInstances_busy(name));
        }
        try {
            state.delete(name);
        } finally {
            state.release(name);
        }
        LOGGER.log(
                Level.INFO,
                "{0} had the record of agent {1} removed without running its destroy command",
                new Object[] {Jenkins.getAuthentication2().getName(), name});
        return HttpResponses.redirectToDot();
    }

    private static void checkName(@CheckForNull String name) {
        if (!AgentStateDirectory.isValidName(name)) {
            throw HttpResponses.errorWithoutStack(400, Messages.OrphanedInstances_invalidName());
        }
    }

    /** One agent on the page. */
    public static final class Row {

        private final String name;

        private final AgentStateDirectory.Record record;

        private Row(@NonNull String name, @NonNull AgentStateDirectory.Record record) {
            this.name = name;
            this.record = record;
        }

        @NonNull
        public String getName() {
            return name;
        }

        @NonNull
        public String getCloud() {
            return record.cloud();
        }

        @NonNull
        public String getTemplate() {
            return record.template();
        }

        /** Why the instance could not be destroyed at the last attempt, if there has been one. */
        @CheckForNull
        public String getFailure() {
            return record.lastFailure();
        }
    }
}
