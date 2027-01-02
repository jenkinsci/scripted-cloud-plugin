package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.model.Failure;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Saveable;
import hudson.model.labels.LabelAtom;
import hudson.slaves.NodeProperty;
import hudson.slaves.NodePropertyDescriptor;
import hudson.util.DescribableList;
import hudson.util.FormValidation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Describes one kind of agent that a {@link ScriptedCloud} can provision: which builds it serves and the commands that
 * create and destroy its instances.
 */
public class ScriptedCloudAgentTemplate extends AbstractDescribableImpl<ScriptedCloudAgentTemplate> {

    public static final String DEFAULT_REMOTE_FS = "/home/jenkins/agent";

    public static final int DEFAULT_COMMAND_TIMEOUT_SECONDS = 600;

    public static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 300;

    private final String name;

    private String labelString = "";

    /** The labels in {@link #labelString}, parsed when first asked for. */
    @CheckForNull
    private transient volatile Set<LabelAtom> labelSet;

    private Node.Mode mode = Node.Mode.EXCLUSIVE;

    private String remoteFS = DEFAULT_REMOTE_FS;

    @CheckForNull
    private Integer instanceCap;

    private String provisionCommand = "";

    private String destroyCommand = "";

    /** {@code null} if there are none, so that an empty list is not saved. */
    @CheckForNull
    private List<CredentialBinding> credentials;

    private int commandTimeout = DEFAULT_COMMAND_TIMEOUT_SECONDS;

    private int connectTimeout = DEFAULT_CONNECT_TIMEOUT_SECONDS;

    private DescribableList<NodeProperty<?>, NodePropertyDescriptor> nodeProperties =
            new DescribableList<>(Saveable.NOOP);

    /**
     * @throws Failure if the name cannot be used as the prefix of an agent name
     */
    @DataBoundConstructor
    public ScriptedCloudAgentTemplate(String name) {
        this.name = Util.fixNull(name).trim();
        FormValidation validation = DescriptorImpl.checkName(this.name);
        if (validation.kind != FormValidation.Kind.OK) {
            throw new Failure(Messages.ScriptedCloudAgentTemplate_invalidName(this.name, validation.getMessage()));
        }
    }

    /** The prefix of the names of the agents made from this template, and the name by which the cloud finds it. */
    @NonNull
    public String getName() {
        return name;
    }

    @NonNull
    public String getLabelString() {
        return labelString;
    }

    @DataBoundSetter
    public void setLabelString(String labelString) {
        this.labelString = Util.fixNull(labelString).trim();
        this.labelSet = null;
    }

    @NonNull
    public Set<LabelAtom> getLabelSet() {
        Set<LabelAtom> labels = labelSet;
        if (labels == null) {
            labels = Collections.unmodifiableSet(Label.parse(labelString));
            labelSet = labels;
        }
        return labels;
    }

    @NonNull
    public Node.Mode getMode() {
        return mode;
    }

    @DataBoundSetter
    public void setMode(Node.Mode mode) {
        this.mode = mode == null ? Node.Mode.EXCLUSIVE : mode;
    }

    @NonNull
    public String getRemoteFS() {
        return remoteFS;
    }

    @DataBoundSetter
    public void setRemoteFS(String remoteFS) {
        String value = Util.fixEmptyAndTrim(remoteFS);
        this.remoteFS = value == null ? DEFAULT_REMOTE_FS : value;
    }

    /**
     * The largest number of agents of this template that may exist at once, or {@code null} if only the cap of the
     * cloud applies.
     */
    @CheckForNull
    public Integer getInstanceCap() {
        return instanceCap;
    }

    /**
     * @throws Failure if the value is negative
     */
    @DataBoundSetter
    public void setInstanceCap(@CheckForNull Integer instanceCap) {
        if (instanceCap != null && instanceCap < 0) {
            throw new Failure(Messages.ScriptedCloudAgentTemplate_invalidInstanceCap(name));
        }
        this.instanceCap = instanceCap;
    }

    int getEffectiveInstanceCap() {
        return instanceCap == null ? Integer.MAX_VALUE : instanceCap;
    }

    @NonNull
    public String getProvisionCommand() {
        return provisionCommand;
    }

    @DataBoundSetter
    public void setProvisionCommand(String provisionCommand) {
        this.provisionCommand = normalize(provisionCommand);
    }

    @NonNull
    public String getDestroyCommand() {
        return destroyCommand;
    }

    @DataBoundSetter
    public void setDestroyCommand(String destroyCommand) {
        this.destroyCommand = normalize(destroyCommand);
    }

    /** The credentials that both commands get, as environment variables. */
    @NonNull
    public List<CredentialBinding> getCredentials() {
        return credentials == null ? List.of() : Collections.unmodifiableList(credentials);
    }

    /**
     * @throws Failure if a variable name cannot be used, or if two credentials are bound to the same variable, in which
     *     case it would be unclear which of them the commands get
     */
    @DataBoundSetter
    public void setCredentials(@CheckForNull List<CredentialBinding> credentials) {
        Set<String> variables = new HashSet<>();
        for (CredentialBinding binding : Util.fixNull(credentials)) {
            FormValidation validation = CredentialBinding.checkVariable(binding.getVariable());
            if (validation.kind != FormValidation.Kind.OK) {
                throw new Failure(Messages.ScriptedCloudAgentTemplate_invalidVariable(
                        name, binding.getVariable(), validation.getMessage()));
            }
            if (!variables.add(binding.getVariable().toUpperCase(Locale.ROOT))) {
                throw new Failure(Messages.ScriptedCloudAgentTemplate_duplicateVariable(name, binding.getVariable()));
            }
        }
        // A plain list is saved as nothing but its elements.
        this.credentials = credentials == null || credentials.isEmpty() ? null : new ArrayList<>(credentials);
    }

    /** How long the provision command, and likewise the destroy command, may run. */
    public int getCommandTimeout() {
        return commandTimeout;
    }

    /**
     * @throws Failure if the value is not positive
     */
    @DataBoundSetter
    public void setCommandTimeout(int commandTimeout) {
        if (commandTimeout <= 0) {
            throw new Failure(Messages.ScriptedCloudAgentTemplate_invalidTimeout(name));
        }
        this.commandTimeout = commandTimeout;
    }

    /** How long the agent may take to connect once the provision command has returned. */
    public int getConnectTimeout() {
        return connectTimeout;
    }

    /**
     * @throws Failure if the value is not positive
     */
    @DataBoundSetter
    public void setConnectTimeout(int connectTimeout) {
        if (connectTimeout <= 0) {
            throw new Failure(Messages.ScriptedCloudAgentTemplate_invalidTimeout(name));
        }
        this.connectTimeout = connectTimeout;
    }

    /**
     * How many minutes an agent may wait for its build before it is destroyed. An agent that is still being launched
     * counts as idle, so this is the longest that a launch may take, plus a minute to spare.
     */
    int getRetentionTimeout() {
        long launchSeconds = (long) commandTimeout + connectTimeout;
        return (int) Math.ceilDiv(launchSeconds, 60L) + 1;
    }

    /** Node properties given to each agent. The form needs them as a {@link DescribableList}. */
    @NonNull
    public DescribableList<NodeProperty<?>, NodePropertyDescriptor> getNodeProperties() {
        return nodeProperties;
    }

    @DataBoundSetter
    public void setNodeProperties(List<? extends NodeProperty<?>> nodeProperties) {
        this.nodeProperties = new DescribableList<>(Saveable.NOOP, nodeProperties == null ? List.of() : nodeProperties);
    }

    /**
     * Whether agents of this template can run builds that ask for the given label, or builds that ask for none when
     * the label is {@code null}.
     */
    public boolean matches(@CheckForNull Label label) {
        if (label == null) {
            return mode == Node.Mode.NORMAL;
        }
        return label.matches(getLabelSet());
    }

    /** Browsers submit text areas with CR LF line endings, and a shell would take the CR for part of the command. */
    private static String normalize(String command) {
        return Util.fixNull(command).replace("\r\n", "\n").trim();
    }

    @Override
    public String toString() {
        return "ScriptedCloudAgentTemplate[" + name + "]";
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ScriptedCloudAgentTemplate> {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.ScriptedCloudAgentTemplate_displayName();
        }

        public String getDefaultRemoteFS() {
            return DEFAULT_REMOTE_FS;
        }

        public int getDefaultCommandTimeout() {
            return DEFAULT_COMMAND_TIMEOUT_SECONDS;
        }

        public int getDefaultConnectTimeout() {
            return DEFAULT_CONNECT_TIMEOUT_SECONDS;
        }

        public List<NodePropertyDescriptor> getNodePropertyDescriptors() {
            return NodePropertyDescriptor.for_(NodeProperty.all(), ScriptedCloudAgent.class);
        }

        @RequirePOST
        public FormValidation doCheckName(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return checkName(value);
        }

        @RequirePOST
        public FormValidation doCheckLabelString(@QueryParameter String value, @QueryParameter String mode) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            if (Util.fixEmptyAndTrim(value) == null && !Node.Mode.NORMAL.name().equals(mode)) {
                return FormValidation.warning(Messages.ScriptedCloudAgentTemplate_noLabels());
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public FormValidation doCheckRemoteFS(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return FormValidation.validateRequired(value);
        }

        @RequirePOST
        public FormValidation doCheckInstanceCap(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.ok()
                    : FormValidation.validateNonNegativeInteger(value);
        }

        @RequirePOST
        public FormValidation doCheckProvisionCommand(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return FormValidation.validateRequired(value);
        }

        @RequirePOST
        public FormValidation doCheckDestroyCommand(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.warning(Messages.ScriptedCloudAgentTemplate_noDestroyCommand());
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public FormValidation doCheckCommandTimeout(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return FormValidation.validatePositiveInteger(value);
        }

        @RequirePOST
        public FormValidation doCheckConnectTimeout(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return FormValidation.validatePositiveInteger(value);
        }

        /** Template names become part of agent names, which are used as resource names and as a path segment. */
        static FormValidation checkName(String value) {
            String name = Util.fixEmptyAndTrim(value);
            if (name == null) {
                return FormValidation.error(Messages.ScriptedCloudAgentTemplate_nameRequired());
            }
            if (!AgentStateDirectory.isValidName(name)) {
                return FormValidation.error(Messages.ScriptedCloudAgentTemplate_nameInvalid());
            }
            if (name.length() > MAX_NAME_LENGTH) {
                return FormValidation.error(Messages.ScriptedCloudAgentTemplate_nameTooLong(MAX_NAME_LENGTH));
            }
            return FormValidation.ok();
        }
    }

    /** Leaves room for the suffix within the 63 characters that DNS labels and many cloud resource names allow. */
    static final int MAX_NAME_LENGTH = 63 - 1 - ScriptedCloud.SUFFIX_LENGTH;
}
