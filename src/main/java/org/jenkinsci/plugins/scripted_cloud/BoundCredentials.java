package org.jenkinsci.plugins.scripted_cloud;

import com.cloudbees.jenkins.plugins.sshcredentials.SSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsMatcher;
import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernameCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Functions;
import hudson.Util;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.util.Secret;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.credentialsbinding.masking.SecretPatterns;
import org.jenkinsci.plugins.plaincredentials.FileCredentials;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

/**
 * The credentials of a template, made available to one run of one command and taken away again when closed.
 *
 * <p>What a command gets for a credential that is bound to the variable {@code X} depends on the type of the
 * credential, as it does for {@code credentials()} in Declarative Pipeline:
 *
 * <ul>
 *   <li>secret text: {@code X};
 *   <li>secret file: {@code X}, the path of a copy of the file;
 *   <li>username and password: {@code X} as {@code username:password}, {@code X_USR}, and {@code X_PSW};
 *   <li>SSH username with private key: {@code X}, the path of a file with the key; {@code X_USR}; and {@code X_PSW},
 *       the passphrase, which is empty if the key has none.
 * </ul>
 *
 * <p>Credentials are looked up as Jenkins itself rather than as a user, so an administrator can keep them away from
 * jobs by giving them the system scope. Each command gets a directory of its own for credential files. That directory
 * is not the working directory of the agent, because the working directory can outlast the command by far.
 */
final class BoundCredentials implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(BoundCredentials.class.getName());

    /** The types of credentials that can be bound. */
    static final CredentialsMatcher SUPPORTED = CredentialsMatchers.anyOf(
            CredentialsMatchers.instanceOf(StringCredentials.class),
            CredentialsMatchers.instanceOf(FileCredentials.class),
            CredentialsMatchers.instanceOf(StandardUsernamePasswordCredentials.class),
            CredentialsMatchers.instanceOf(SSHUserPrivateKey.class));

    /** The prefix of the names of the directories that hold credential files. No agent name begins with a dot. */
    static final String DIRECTORY_PREFIX = ".credentials-";

    private static final String USERNAME_SUFFIX = "_USR";

    private static final String PASSWORD_SUFFIX = "_PSW";

    /** The variables that the credentials set. {@link EnvVars} compares names without regard to case on every system. */
    private final EnvVars env = new EnvVars();

    /** The names of the variables in {@link #env} that hold a secret. */
    private final Set<String> secretVariables = new LinkedHashSet<>();

    @CheckForNull
    private Path directory;

    private BoundCredentials() {}

    /**
     * Looks up the credentials and writes the files.
     *
     * @param node the agent that the command is run for, if there still is one, so that Jenkins can show where each
     *     credential is used
     * @throws AbortException if a credential does not exist, is of a type that cannot be bound, has a value that no
     *     variable can hold, or would set a variable that another one sets
     * @throws IOException if a credential cannot be read or its file cannot be written
     */
    @NonNull
    static BoundCredentials bind(@NonNull List<CredentialBinding> bindings, @CheckForNull Node node)
            throws IOException {
        BoundCredentials bound = new BoundCredentials();
        boolean complete = false;
        try {
            for (CredentialBinding binding : bindings) {
                bound.add(binding, node);
            }
            complete = true;
            return bound;
        } catch (RuntimeException e) {
            // Reading a credential can fail with an unchecked exception, such as a CredentialsUnavailableException if
            // its value is fetched from an external store that cannot be reached.
            throw new IOException(e);
        } finally {
            if (!complete) {
                // Nobody gets to close it, so delete the files that were written before something went wrong.
                bound.close();
            }
        }
    }

    /** The credential of this ID that Jenkins itself may use, if any. */
    @CheckForNull
    static StandardCredentials find(@NonNull String id) {
        return CredentialsProvider.findCredentialByIdInItemGroup(
                id, StandardCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of());
    }

    private void add(CredentialBinding binding, @CheckForNull Node node) throws IOException {
        String variable = binding.getVariable();
        String id = binding.getCredentialsId();
        StandardCredentials credentials = find(id);
        if (credentials == null) {
            throw new AbortException(Messages.BoundCredentials_notFound(id));
        }
        if (credentials instanceof StringCredentials string) {
            secret(variable, Secret.toString(string.getSecret()));
        } else if (credentials instanceof FileCredentials file) {
            try (InputStream content = file.getContent()) {
                value(variable, write(variable, fileName(file.getFileName()), content));
            }
        } else if (credentials instanceof StandardUsernamePasswordCredentials login) {
            String password = Secret.toString(login.getPassword());
            secret(variable, login.getUsername() + ":" + password);
            username(variable, login);
            secret(variable + PASSWORD_SUFFIX, password);
        } else if (credentials instanceof SSHUserPrivateKey key) {
            // All keys go into one file, each ending with a line feed, because ssh refuses a key whose last line is
            // not terminated.
            String keys = key.getPrivateKeys().stream()
                    .map(k -> Util.ensureEndsWith(k, "\n"))
                    .collect(Collectors.joining());
            try (InputStream content = new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8))) {
                value(variable, write(variable, "key", content));
            }
            username(variable, key);
            secret(variable + PASSWORD_SUFFIX, Secret.toString(key.getPassphrase()));
        } else {
            throw new AbortException(Messages.BoundCredentials_unsupported(
                    id, credentials.getDescriptor().getDisplayName()));
        }
        if (node != null) {
            CredentialsProvider.track(node, credentials);
        }
    }

    private void username(String variable, StandardUsernameCredentials credentials) throws AbortException {
        if (credentials.isUsernameSecret()) {
            secret(variable + USERNAME_SUFFIX, credentials.getUsername());
        } else {
            value(variable + USERNAME_SUFFIX, credentials.getUsername());
        }
    }

    private void secret(String variable, String value) throws AbortException {
        value(variable, value);
        // An empty value, such as the passphrase of a key that has none, leaves nothing to mask.
        if (!value.isEmpty()) {
            secretVariables.add(variable);
        }
    }

    private void value(String variable, String value) throws AbortException {
        if (env.containsKey(variable)) {
            throw new AbortException(Messages.BoundCredentials_boundTwice(variable));
        }
        if (value.indexOf('\0') >= 0) {
            // Without this check, starting the command would fail with an exception whose message quotes the value.
            throw new AbortException(Messages.BoundCredentials_nul(variable));
        }
        env.put(variable, value);
    }

    /**
     * The last segment of the name that a file was uploaded under, because some tools care what a file is called, or
     * {@code file} if there is no usable name.
     */
    private static String fileName(@CheckForNull String uploaded) {
        String name = Util.getFileName(Util.fixNull(uploaded));
        return name.isBlank() || name.equals(".") || name.equals("..") ? "file" : name;
    }

    /**
     * Writes a file that only the user that Jenkins runs as can read. Each file goes into a directory of its own, so
     * two files with the same name do not collide.
     *
     * @return the absolute path of the file
     */
    private String write(String variable, String name, InputStream content) throws IOException {
        Path parent = Files.createDirectory(directory().resolve(variable), AgentStateDirectory.ownerOnly());
        Path file = parent.resolve(name);
        if (!parent.equals(file.getParent())) {
            throw new IOException("Not a file name: " + name);
        }
        try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            content.transferTo(out);
        }
        if (AgentStateDirectory.POSIX) {
            Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ));
        }
        return file.toAbsolutePath().toString();
    }

    private Path directory() throws IOException {
        if (directory == null) {
            Path root = AgentStateDirectory.get().root().toPath();
            Files.createDirectories(root);
            directory = Files.createTempDirectory(root, DIRECTORY_PREFIX, AgentStateDirectory.ownerOnly());
        }
        return directory;
    }

    /**
     * Runs a command with these credentials, and with their secrets masked in its output.
     *
     * @param pluginVariables the variables that the plugin itself gives to the command
     * @param cancelled tells whether to stop the command early
     * @param otherSecrets further values that must not appear in the output
     * @return the exit code
     * @see CommandRunner#run
     */
    int run(
            @NonNull String command,
            @NonNull EnvVars pluginVariables,
            @NonNull File dir,
            int timeoutSeconds,
            @NonNull TaskListener listener,
            @NonNull BooleanSupplier cancelled,
            @NonNull String... otherSecrets)
            throws IOException, InterruptedException {
        // The variables of the plugin are added last, so that no credential can replace one of them.
        EnvVars all = env();
        all.putAll(pluginVariables);
        String notice = maskingNotice(Functions.isWindows());
        if (notice != null) {
            listener.getLogger().println(notice);
        }
        List<String> masked = new ArrayList<>(secrets());
        Collections.addAll(masked, otherSecrets);
        return CommandRunner.run(command, all, dir, timeoutSeconds, listener, pattern(masked), cancelled);
    }

    /** The variables that the credentials set. */
    @NonNull
    EnvVars env() {
        return new EnvVars(env);
    }

    /** The values that must not appear in the output of the command. */
    @NonNull
    Collection<String> secrets() {
        return secretVariables.stream().map(env::get).toList();
    }

    /**
     * The line that tells readers of the output which variables are masked, or {@code null} if no variable holds a
     * secret.
     *
     * @param windows whether the command is a batch file
     */
    @CheckForNull
    String maskingNotice(boolean windows) {
        if (secretVariables.isEmpty()) {
            return null;
        }
        return Messages.BoundCredentials_masking(secretVariables.stream()
                .map(variable -> windows ? "%" + variable + "%" : "$" + variable)
                .collect(Collectors.joining(" or ")));
    }

    /**
     * A pattern that matches the given values in the forms in which a command is likely to print them, or {@code null}
     * if there is nothing to match.
     */
    @CheckForNull
    static Pattern pattern(@NonNull Collection<String> secrets) {
        Pattern pattern = SecretPatterns.getAggregateSecretPattern(secrets);
        return pattern.pattern().isEmpty() ? null : pattern;
    }

    /**
     * Deletes the credential files. This never throws: files that cannot be deleted now are deleted when Jenkins next
     * starts.
     */
    @Override
    public void close() {
        if (directory != null) {
            deleteOrLog(directory.toFile());
            directory = null;
        }
    }

    private static void deleteOrLog(File dir) {
        try {
            Util.deleteRecursive(dir);
        } catch (IOException e) {
            LOGGER.log(
                    Level.WARNING,
                    e,
                    () -> "Could not delete " + dir + "; it will be deleted when Jenkins next starts");
        }
    }

    /**
     * Deletes the credential files that an earlier Jenkins process left behind, either because it was stopped while a
     * command was running or because it could not delete them when the command ended. Jenkins calls this when it
     * starts, before any command runs.
     *
     * @param root the directory that holds the directories of all commands
     */
    static void deleteLeftovers(@NonNull File root) {
        File[] found =
                root.listFiles(file -> file.isDirectory() && file.getName().startsWith(DIRECTORY_PREFIX));
        if (found != null) {
            for (File dir : found) {
                deleteOrLog(dir);
            }
        }
    }
}
