package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.Failure;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import hudson.util.FormValidation;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * A cloud whose agents are created and destroyed by commands that an administrator defines.
 *
 * <p>Jenkins asks for agents through {@link #provision(CloudState, int)}. Each agent is added as a node first. Its
 * launcher then runs the provision command of its {@linkplain ScriptedCloudAgentTemplate template}, which is expected
 * to start something that connects back as an inbound agent. The destroy command of the same template runs when the
 * agent is removed; see {@link GarbageCollection}.
 *
 * <p>An agent refers to its template by name, so that a correction to a template also applies to the agents that
 * already exist.
 */
public class ScriptedCloud extends Cloud {

    private static final Logger LOGGER = Logger.getLogger(ScriptedCloud.class.getName());

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Suffixes are made of these characters. There are no vowels, so that no suffix spells a word. */
    private static final String RANDOM_CHARS = "bcdfghjklmnpqrstvwxz0123456789";

    static final int SUFFIX_LENGTH = 5;

    /**
     * The instance cap of a cloud that does not set one. Every agent that is being provisioned or destroyed is also a
     * process on the controller, so there is always a limit.
     */
    public static final int DEFAULT_INSTANCE_CAP = 100;

    private int instanceCap = DEFAULT_INSTANCE_CAP;

    private List<ScriptedCloudAgentTemplate> templates = new ArrayList<>();

    @DataBoundConstructor
    public ScriptedCloud(String name) {
        super(name);
    }

    /** The scripted cloud of this name, or {@code null} if there is none or the cloud is of another kind. */
    @CheckForNull
    static ScriptedCloud get(@CheckForNull String name) {
        return Jenkins.get().clouds.getByName(name) instanceof ScriptedCloud cloud ? cloud : null;
    }

    /** The largest number of agents of this cloud that may exist at once. */
    public int getInstanceCap() {
        return instanceCap;
    }

    /**
     * @throws Failure if there is no value or the value is negative
     */
    @DataBoundSetter
    public void setInstanceCap(@CheckForNull Integer instanceCap) {
        if (instanceCap == null || instanceCap < 0) {
            throw new Failure(Messages.ScriptedCloud_invalidInstanceCap(name));
        }
        this.instanceCap = instanceCap;
    }

    @NonNull
    public List<ScriptedCloudAgentTemplate> getTemplates() {
        return Collections.unmodifiableList(templates);
    }

    /**
     * @throws Failure if a template has no provision command, or if two templates have the same name. Agents are
     *     named after their template, and the cloud finds a template by its name.
     */
    @DataBoundSetter
    public void setTemplates(List<ScriptedCloudAgentTemplate> templates) {
        Set<String> names = new HashSet<>();
        for (ScriptedCloudAgentTemplate template : Util.fixNull(templates)) {
            if (template.getProvisionCommand().isEmpty()) {
                throw new Failure(Messages.ScriptedCloud_noProvisionCommand(template.getName()));
            }
            if (!names.add(template.getName())) {
                throw new Failure(Messages.ScriptedCloud_duplicateTemplate(template.getName()));
            }
        }
        this.templates = new ArrayList<>(Util.fixNull(templates));
    }

    @CheckForNull
    public ScriptedCloudAgentTemplate getTemplate(@CheckForNull String templateName) {
        for (ScriptedCloudAgentTemplate template : templates) {
            if (template.getName().equals(templateName)) {
                return template;
            }
        }
        return null;
    }

    /** The templates whose agents could run builds for the given label, in the order in which they are configured. */
    @NonNull
    public List<ScriptedCloudAgentTemplate> getTemplatesFor(@CheckForNull Label label) {
        List<ScriptedCloudAgentTemplate> matching = new ArrayList<>();
        for (ScriptedCloudAgentTemplate template : templates) {
            if (template.matches(label)) {
                matching.add(template);
            }
        }
        return matching;
    }

    @Override
    public boolean canProvision(@NonNull CloudState state) {
        return !getTemplatesFor(state.getLabel()).isEmpty();
    }

    /**
     * Plans at most {@code excessWorkload} agents, and fewer if the instance caps leave no room for that many. Working
     * out how many agents the waiting builds need is the job of the provisioning strategy; see
     * {@link NoDelayProvisionerStrategy}.
     *
     * <p>This method only looks at what is in memory. Jenkins calls it while builds are waiting, and all labels share
     * one lock here, so it must not wait for a disk or a network.
     */
    @NonNull
    @Override
    public Collection<NodeProvisioner.PlannedNode> provision(@NonNull CloudState state, int excessWorkload) {
        Label label = state.getLabel();
        InFlightAgents inFlight = InFlightAgents.get();
        synchronized (inFlight) {
            Map<String, AgentStateDirectory.Record> records =
                    AgentStateDirectory.get().records();
            Map<String, ScriptedCloudAgent> agents = inFlight.agents();
            // Names are unique among the agents and records of all scripted clouds, which share one directory.
            Set<String> taken = new HashSet<>(records.keySet());
            taken.addAll(agents.keySet());

            // The template of everything that counts against the caps of this cloud, by agent name. Whatever an agent
            // was made of exists until its destroy command has succeeded, so a record counts even if no agent stands
            // for it any more.
            Map<String, String> templates = new HashMap<>();
            records.forEach((agentName, record) -> {
                if (name.equals(record.cloud())) {
                    templates.put(agentName, record.template());
                }
            });
            agents.forEach((agentName, agent) -> {
                if (name.equals(agent.getCloudName())) {
                    templates.put(agentName, agent.getTemplateName());
                }
            });

            int cloudRoom = instanceCap - templates.size();
            if (cloudRoom <= 0) {
                LOGGER.log(Level.FINE, "{0}: instance cap of {1} reached", new Object[] {name, instanceCap});
                return List.of();
            }
            for (ScriptedCloudAgentTemplate template : getTemplatesFor(label)) {
                int ofTemplate = Collections.frequency(templates.values(), template.getName());
                int count =
                        Math.min(excessWorkload, Math.min(cloudRoom, template.getEffectiveInstanceCap() - ofTemplate));
                if (count <= 0) {
                    LOGGER.log(Level.FINE, "{0}: instance cap of {1} reached for template {2}", new Object[] {
                        name, template.getInstanceCap(), template.getName()
                    });
                    continue;
                }
                List<NodeProvisioner.PlannedNode> plannedNodes = new ArrayList<>();
                try {
                    for (int i = 0; i < count; i++) {
                        ScriptedCloudAgent agent =
                                new ScriptedCloudAgent(newAgentName(template, taken), this, template);
                        plannedNodes.add(inFlight.plan(agent));
                        taken.add(agent.getNodeName());
                    }
                } catch (Descriptor.FormException | IOException e) {
                    LOGGER.log(Level.WARNING, e, () -> name + ": could not create an agent from " + template);
                }
                LOGGER.log(Level.FINE, "{0}: label {1}, asked for {2}, planned {3}", new Object[] {
                    name, label, excessWorkload, plannedNodes
                });
                return plannedNodes;
            }
            return List.of();
        }
    }

    /**
     * The variables that the commands of an agent get, apart from its credentials and, for the provision command, the
     * agent's secret.
     *
     * @throws AbortException if Jenkins has no URL for agents to connect to
     */
    @NonNull
    EnvVars environment(@NonNull ScriptedCloudAgentTemplate template, @NonNull String agentName) throws AbortException {
        // Jenkins#getRootUrl would fall back to the URL of the current request, which is where a user's browser found
        // Jenkins and not necessarily where agents find it.
        String url = JenkinsLocationConfiguration.get().getUrl();
        if (url == null) {
            throw new AbortException(Messages.ScriptedCloud_noJenkinsUrl());
        }
        EnvVars env = new EnvVars();
        // Saving the system configuration adds the trailing slash, but a file that was written by hand may lack it.
        env.put("JENKINS_URL", Util.ensureEndsWith(url, "/"));
        env.put("JENKINS_AGENT_NAME", agentName);
        env.put("JENKINS_AGENT_WORKDIR", template.getRemoteFS());
        env.put("JENKINS_CLOUD_NAME", name);
        env.put("JENKINS_TEMPLATE_NAME", template.getName());
        env.put("JENKINS_AGENT_LABELS", template.getLabelString());
        return env;
    }

    /** A name that no node has and that is not in {@code taken}. */
    private static String newAgentName(ScriptedCloudAgentTemplate template, Set<String> taken) {
        Jenkins jenkins = Jenkins.get();
        while (true) {
            String candidate = String.join("-", template.getName(), generateRandomSuffix());
            if (jenkins.getNode(candidate) == null && !taken.contains(candidate)) {
                return candidate;
            }
        }
    }

    private static String generateRandomSuffix() {
        StringBuilder sb = new StringBuilder(SUFFIX_LENGTH);
        for (int i = 0; i < SUFFIX_LENGTH; i++) {
            sb.append(RANDOM_CHARS.charAt(RANDOM.nextInt(RANDOM_CHARS.length())));
        }
        return sb.toString();
    }

    @Extension
    @Symbol("scriptedCloud")
    public static class DescriptorImpl extends Descriptor<Cloud> {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.ScriptedCloud_displayName();
        }

        public int getDefaultInstanceCap() {
            return DEFAULT_INSTANCE_CAP;
        }

        @RequirePOST
        public FormValidation doCheckInstanceCap(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return FormValidation.validateNonNegativeInteger(value);
        }
    }
}
