package org.jenkinsci.plugins.scripted_cloud;

import hudson.AbortException;
import hudson.EnvVars;
import hudson.Functions;
import hudson.model.Descriptor;
import hudson.model.TaskListener;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.SlaveComputer;
import hudson.util.StreamTaskListener;
import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cloudstats.CloudStatistics;
import org.jenkinsci.plugins.cloudstats.PhaseExecutionAttachment;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;

/**
 * Launches a {@link ScriptedCloudAgent} by running the provision command of its template and then waiting for the
 * agent to connect.
 *
 * <p>This is a {@link JNLPLauncher} because Jenkins only accepts an inbound connection for an agent that has one.
 */
public class ScriptedCloudLauncher extends JNLPLauncher {

    private static final Logger LOGGER = Logger.getLogger(ScriptedCloudLauncher.class.getName());

    private static final long POLL_MILLIS = 250;

    /** The variable by whose value the processes of one run of a provision command can be found. */
    static final String COOKIE_VARIABLE = "JENKINS_PROVISION_COOKIE";

    private static final DescriptorImpl DESCRIPTOR = new DescriptorImpl();

    /**
     * Launches the agent unless that has been done before. This method does not throw when the launch fails, because
     * Jenkins would only log the exception. Instead it terminates the agent. That removes the node, so that the cloud
     * is asked for another agent, and has the destroy command run.
     */
    @Override
    public void launch(SlaveComputer slaveComputer, TaskListener listener) {
        if (!(slaveComputer instanceof ScriptedCloudComputer computer)) {
            throw new IllegalArgumentException("Not a scripted cloud agent: " + slaveComputer.getName());
        }
        ScriptedCloudAgent agent = computer.getNode();
        if (agent == null) {
            return;
        }
        if (agent.isLaunched()) {
            listener.getLogger().println(Messages.ScriptedCloudLauncher_alreadyLaunched());
            return;
        }
        if (!computer.beginLaunch()) {
            // Either another thread is launching the agent, or the agent is going away.
            return;
        }
        String name = agent.getNodeName();
        Transcript transcript = new Transcript(listener);
        Exception failure = null;
        try (StreamTaskListener commandListener = transcript.listener()) {
            provision(agent, computer, commandListener);
            // The agent accepts tasks before it stops counting as being launched. In between, Jenkins would see an
            // agent that is neither on its way nor available, and would provision another one for the same build.
            agent = computer.getNode();
            if (agent != null && !computer.isCancelled()) {
                agent.setLaunched();
            }
        } catch (IOException | InterruptedException e) {
            failure = e;
        } finally {
            computer.endLaunch();
        }
        if (computer.isCancelled()) {
            // Whoever is removing the agent sees to the rest, even if the agent connected in time. The destroy command
            // could not run while the provision command did, so ask for it again in case it was due in the meantime.
            listener.getLogger().println(Messages.ScriptedCloudLauncher_cancelled());
            GarbageCollection.collectSoon(name);
        } else if (failure == null) {
            launchSucceeded(computer, transcript, listener);
        } else {
            launchFailed(computer, failure, transcript, listener);
        }
    }

    private static void launchSucceeded(ScriptedCloudComputer computer, Transcript transcript, TaskListener listener) {
        ScriptedCloudAgent agent = computer.getNode();
        if (agent != null) {
            try {
                agent.save();
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, e, () -> "Could not save " + computer.getName());
            }
        }
        // The agent accepts builds from now on, which the queue would otherwise only notice at its next pass.
        Jenkins.get().getQueue().scheduleMaintenance();
        // Jenkins emptied the log when the agent connected, so the output of the command is written again.
        try {
            listener.getLogger().write(transcript.toByteArray());
        } catch (IOException e) {
            LOGGER.log(Level.FINE, e, () -> "Could not write to the log of " + computer.getName());
        }
        listener.getLogger().println(Messages.ScriptedCloudLauncher_connected());
    }

    /** Reports the failure and terminates the agent. */
    private static void launchFailed(
            ScriptedCloudComputer computer, Exception failure, Transcript transcript, TaskListener listener) {
        // The log of the agent is deleted together with the node, so the system log gets the output as well.
        String summary = "Provisioning of agent " + computer.getName() + " failed";
        if (failure instanceof AbortException) {
            listener.error(failure.getMessage());
            LOGGER.log(
                    Level.WARNING, "{0}: {1}\n{2}", new Object[] {summary, failure.getMessage(), transcript.toString()
                    });
        } else {
            Functions.printStackTrace(failure, listener.error(Messages.ScriptedCloudLauncher_failed()));
            LOGGER.log(Level.WARNING, summary + "\n" + transcript, failure);
        }
        ScriptedCloudAgent agent = computer.getNode();
        if (agent != null) {
            recordFailure(agent, failure);
            try {
                agent.terminate();
            } catch (IOException | InterruptedException e) {
                Functions.printStackTrace(e, listener.error(Messages.ScriptedCloudLauncher_terminateFailed()));
            }
        }
        if (failure instanceof InterruptedException) {
            // Whoever interrupted this thread still gets to know.
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Adds the failure to the statistics of the agent. Jenkins only reports a planned node that came to nothing, and
     * this one became a node, so without this the statistics would say that all went well.
     */
    private static void recordFailure(ScriptedCloudAgent agent, Exception failure) {
        CloudStatistics statistics = CloudStatistics.get();
        ProvisioningActivity activity = statistics.getActivityFor(agent);
        if (activity != null) {
            // The current phase is not always that of launching, because the agent may have connected before its
            // provision command failed.
            statistics.attach(
                    activity,
                    activity.getCurrentPhase(),
                    new PhaseExecutionAttachment.ExceptionAttachment(ProvisioningActivity.Status.FAIL, failure));
        }
    }

    /** Runs the provision command and then waits for the agent to connect. */
    private static void provision(ScriptedCloudAgent agent, ScriptedCloudComputer computer, TaskListener listener)
            throws IOException, InterruptedException {
        String name = agent.getNodeName();
        ScriptedCloud cloud = ScriptedCloud.get(agent.getCloudName());
        ScriptedCloudAgentTemplate template = cloud == null ? null : cloud.getTemplate(agent.getTemplateName());
        if (template == null) {
            throw new AbortException(
                    Messages.ScriptedCloudLauncher_templateGone(agent.getCloudName(), agent.getTemplateName()));
        }
        AgentStateDirectory state = AgentStateDirectory.get();
        // The claim keeps the destroy command from running before the provision command has ended. Otherwise, whatever
        // the provision command created after that would never be destroyed.
        if (!state.tryClaim(name)) {
            throw new AbortException(Messages.ScriptedCloudLauncher_busy(name));
        }
        int exitCode;
        try {
            if (state.get(name) != null) {
                // The record outlasts a restart, so the provision command has been started before, by a Jenkins
                // process that stopped before the agent connected. Running it again under the same name could create
                // a second instance. Failing instead has the agent removed and what exists destroyed.
                throw new AbortException(Messages.ScriptedCloudLauncher_provisionedBefore());
            }
            String secret = computer.getJnlpMac();
            listener.getLogger()
                    .println(Messages.ScriptedCloudLauncher_provisioning(name, cloud.name, template.getName()));
            // The credentials and the variables are prepared before the record is written. If one of them is missing,
            // nothing is created, so there is nothing to destroy, and a template that names a credential that is gone
            // does not leave a record behind for every attempt.
            try (BoundCredentials bound = BoundCredentials.bind(template.getCredentials(), agent)) {
                EnvVars env = cloud.environment(template, name);
                env.put("JENKINS_SECRET", secret);
                // Core marks the processes of a build with such a cookie, to find all of them when it has to kill
                // them. This one is also written to the record, because the command outlives a Jenkins process that
                // is killed.
                String cookie = UUID.randomUUID().toString();
                env.put(COOKIE_VARIABLE, cookie);
                AgentStateDirectory.Record record = new AgentStateDirectory.Record(cloud.name, template.getName());
                File dir = state.create(name, record.provisioning(cookie));
                exitCode = bound.run(
                        template.getProvisionCommand(),
                        env,
                        dir,
                        template.getCommandTimeout(),
                        listener,
                        computer::isCancelled,
                        secret);
                // Only if the command ended by itself, so that what it left running on purpose is for the destroy
                // command to stop. If it was stopped instead, the cookie has whatever is left of it killed before the
                // destroy command runs.
                state.write(name, record);
            }
        } finally {
            state.release(name);
        }
        if (exitCode != 0) {
            throw new AbortException(Messages.ScriptedCloudLauncher_provisionFailed(exitCode));
        }

        int timeout = template.getConnectTimeout();
        listener.getLogger().println(Messages.ScriptedCloudLauncher_waiting(timeout));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        while (computer.getChannel() == null) {
            if (computer.isCancelled()) {
                throw new AbortException(Messages.ScriptedCloudLauncher_cancelled());
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new AbortException(Messages.ScriptedCloudLauncher_connectTimeout(timeout));
            }
            Thread.sleep(POLL_MILLIS);
        }
    }

    @Override
    public Descriptor<ComputerLauncher> getDescriptor() {
        return DESCRIPTOR;
    }

    /**
     * Gives core a descriptor to ask for. It is not an extension, because this launcher is never offered in the UI.
     */
    private static final class DescriptorImpl extends Descriptor<ComputerLauncher> {}
}
