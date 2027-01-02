package org.jenkinsci.plugins.scripted_cloud;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Makes one credential from the Jenkins credentials store available to the commands of a
 * {@link ScriptedCloudAgentTemplate}, as environment variables.
 *
 * <p>Only the name of the first variable is configured. Which variables there are and what they hold depends on the
 * type of the credential, as it does for {@code credentials()} in Declarative Pipeline; see
 * {@link BoundCredentials}.
 */
public class CredentialBinding extends AbstractDescribableImpl<CredentialBinding> {

    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** The prefix of the names of the variables that the plugin itself gives to commands. */
    private static final String RESERVED_PREFIX = "JENKINS_";

    private final String variable;

    private final String credentialsId;

    @DataBoundConstructor
    public CredentialBinding(String variable, String credentialsId) {
        this.variable = Util.fixNull(variable).trim();
        this.credentialsId = Util.fixNull(credentialsId).trim();
    }

    /** The name of the variable, and the prefix of the names of any further variables for the same credential. */
    @NonNull
    public String getVariable() {
        return variable;
    }

    @NonNull
    public String getCredentialsId() {
        return credentialsId;
    }

    /**
     * Says what is wrong with a variable name, if anything. Names are compared without regard to case, because that
     * is how Windows treats environment variables.
     */
    @NonNull
    static FormValidation checkVariable(@CheckForNull String value) {
        String name = Util.fixEmptyAndTrim(value);
        if (name == null) {
            return FormValidation.error(Messages.CredentialBinding_variableRequired());
        }
        if (!VARIABLE.matcher(name).matches()) {
            return FormValidation.error(Messages.CredentialBinding_variableInvalid());
        }
        if (name.toUpperCase(Locale.ROOT).startsWith(RESERVED_PREFIX)) {
            return FormValidation.error(Messages.CredentialBinding_variableReserved(RESERVED_PREFIX));
        }
        return FormValidation.ok();
    }

    @Override
    public String toString() {
        return "CredentialBinding[" + variable + "=" + credentialsId + "]";
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<CredentialBinding> {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.CredentialBinding_displayName();
        }

        /**
         * Lists the credentials that the commands can be given. These are the credentials that Jenkins itself may
         * use, including those that the system scope keeps away from jobs.
         */
        @RequirePOST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            StandardListBoxModel result = new StandardListBoxModel();
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return result.includeCurrentValue(Util.fixNull(credentialsId));
            }
            return result.includeEmptyValue()
                    .includeMatchingAs(
                            ACL.SYSTEM2,
                            Jenkins.get(),
                            StandardCredentials.class,
                            List.of(),
                            BoundCredentials.SUPPORTED)
                    .includeCurrentValue(Util.fixNull(credentialsId));
        }

        @RequirePOST
        public FormValidation doCheckVariable(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return checkVariable(value);
        }

        @RequirePOST
        public FormValidation doCheckCredentialsId(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            String id = Util.fixEmptyAndTrim(value);
            if (id == null) {
                return FormValidation.error(Messages.CredentialBinding_credentialsRequired());
            }
            StandardCredentials credentials = BoundCredentials.find(id);
            if (credentials == null) {
                return FormValidation.warning(Messages.BoundCredentials_notFound(id));
            }
            if (!BoundCredentials.SUPPORTED.matches(credentials)) {
                return FormValidation.error(Messages.BoundCredentials_unsupported(
                        id, credentials.getDescriptor().getDisplayName()));
            }
            return FormValidation.ok();
        }
    }
}
