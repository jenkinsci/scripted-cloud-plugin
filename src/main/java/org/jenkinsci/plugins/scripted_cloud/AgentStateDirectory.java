package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.XmlFile;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.util.XStream2;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.DoNotUse;

/**
 * Keeps track of the instances that agents run on, in {@code $JENKINS_HOME/scripted-cloud/}.
 *
 * <p>Each agent has a record, {@code <agent>.xml}, and a directory, {@code <agent>/}. The directory is the working
 * directory of the agent's provision and destroy commands, so the provision command can leave something there (an
 * instance ID, say) for the destroy command to find. The plugin itself keeps nothing in it.
 *
 * <p>A record stands for an instance that may still exist, and names the cloud and the template that the agent was
 * provisioned from. The destroy command to run is the one that this template has when the time comes, so a correction
 * to a template also applies to the agents that already exist.
 *
 * <p>The record is written before the directory is created and deleted after the directory is gone. Whenever Jenkins
 * stops, the record is therefore still there for as long as there may be something to destroy.
 *
 * <p>A provision command outlives a Jenkins process that is killed or that restarts in place, and would go on to create
 * things after the destroy command has run. So for as long as the provision command may be running, the record also
 * holds the cookie that marks its processes, and they are killed before the destroy command runs.
 *
 * <p>Records are read from disk once, when Jenkins starts, and are kept in memory from then on. That makes it cheap to
 * count them against an instance cap and to list them on a page.
 */
@Extension
public class AgentStateDirectory {

    private static final Logger LOGGER = Logger.getLogger(AgentStateDirectory.class.getName());

    /**
     * Agent names are also used as resource names and as a path segment. Unlike the file name of a record, they never
     * contain a dot.
     */
    static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

    private static final String RECORD_SUFFIX = ".xml";

    static final boolean POSIX =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    /** Records have an XStream of their own, with aliases, so that the files do not name Java classes. */
    private static final XStream2 XSTREAM = new XStream2();

    static {
        XSTREAM.alias("agent", Record.class);
    }

    private final File root;

    private final Map<String, Record> records = new ConcurrentHashMap<>();

    /** Names of the agents for which a provision or destroy command is running, or whose record is being removed. */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    public AgentStateDirectory() {
        root = new File(Jenkins.get().getRootDir(), "scripted-cloud");
        // No command is running yet, so whatever credential files there are were left behind by a Jenkins process
        // that was killed.
        BoundCredentials.deleteLeftovers(root);
        load();
    }

    @NonNull
    static AgentStateDirectory get() {
        return ExtensionList.lookupSingleton(AgentStateDirectory.class);
    }

    /**
     * Has the records read, and leftover credential files deleted, while Jenkins starts. Jenkins would otherwise only
     * create this object when something first asks for it.
     */
    @Initializer(after = InitMilestone.EXTENSIONS_AUGMENTED)
    @Restricted(DoNotUse.class)
    public static void init() {
        get();
    }

    /** The record of one agent. Records are immutable; a change makes a new one. */
    static final class Record {

        private final String cloud;

        private final String template;

        /** Why the destroy command failed the last time it was run. */
        @CheckForNull
        private final String lastFailure;

        /**
         * What the processes of the provision command have in {@link ScriptedCloudLauncher#COOKIE_VARIABLE}, for as
         * long as the command may be running.
         */
        @CheckForNull
        private final String provisionCookie;

        /** The record of an agent whose provision command is not running. */
        Record(@NonNull String cloud, @NonNull String template) {
            this(cloud, template, null, null);
        }

        private Record(
                String cloud, String template, @CheckForNull String lastFailure, @CheckForNull String provisionCookie) {
            this.cloud = cloud;
            this.template = template;
            this.lastFailure = lastFailure;
            this.provisionCookie = provisionCookie;
        }

        /** The name of the cloud that provisioned the agent. */
        @NonNull
        String cloud() {
            return cloud;
        }

        /** The name of the template that the agent was provisioned from, and whose destroy command destroys it. */
        @NonNull
        String template() {
            return template;
        }

        @CheckForNull
        String lastFailure() {
            return lastFailure;
        }

        @CheckForNull
        String provisionCookie() {
            return provisionCookie;
        }

        /** This record while a provision command runs whose processes have the given cookie. */
        @NonNull
        Record provisioning(@NonNull String cookie) {
            return new Record(cloud, template, lastFailure, cookie);
        }

        /** This record after an attempt to destroy the instance failed. */
        @NonNull
        Record failed(@NonNull String failure) {
            return new Record(cloud, template, failure, provisionCookie);
        }

        private boolean isComplete() {
            return cloud != null && template != null;
        }
    }

    static boolean isValidName(@CheckForNull String agentName) {
        return agentName != null && NAME.matcher(agentName).matches();
    }

    @NonNull
    File root() {
        return root;
    }

    /**
     * The working directory of the commands of an agent.
     *
     * @throws IllegalArgumentException if the name could not have been generated by this plugin
     */
    @NonNull
    File directory(@NonNull String agentName) {
        if (!isValidName(agentName)) {
            throw new IllegalArgumentException("Not a scripted cloud agent name: " + agentName);
        }
        return new File(root, agentName);
    }

    /**
     * The file that holds the record of an agent.
     *
     * @throws IllegalArgumentException if the name could not have been generated by this plugin
     */
    @NonNull
    File recordFile(@NonNull String agentName) {
        return new File(directory(agentName).getPath() + RECORD_SUFFIX);
    }

    /**
     * Claims an agent, so that only one thread at a time runs a command for it or removes its record. In particular,
     * the destroy command never runs while the provision command does. This method does not wait.
     *
     * @return {@code false} if the agent is already claimed; otherwise the caller must {@link #release} it
     */
    boolean tryClaim(@NonNull String agentName) {
        return claimed.add(agentName);
    }

    /** Ends a claim. Only the caller for which {@link #tryClaim} returned {@code true} may do this. */
    void release(@NonNull String agentName) {
        claimed.remove(agentName);
    }

    /** The record of an agent, or {@code null} if it has none. */
    @CheckForNull
    Record get(@NonNull String agentName) {
        return records.get(agentName);
    }

    /** A copy of all records by agent name, in alphabetical order. */
    @NonNull
    SortedMap<String, Record> records() {
        return new TreeMap<>(records);
    }

    /**
     * Writes the record of a new agent and then creates its directory.
     *
     * @return the directory
     */
    @NonNull
    File create(@NonNull String agentName, @NonNull Record record) throws IOException {
        write(agentName, record);
        return createDirectory(agentName);
    }

    /**
     * Creates the directory of an agent unless it exists. Only the user that Jenkins runs as can look into it, because
     * commands may leave secrets there, such as a file with the secret of the agent.
     *
     * @return the directory
     */
    @NonNull
    File createDirectory(@NonNull String agentName) throws IOException {
        File dir = directory(agentName);
        Files.createDirectories(dir.toPath(), ownerOnly());
        return dir;
    }

    /**
     * The attributes to create a directory with so that only the user that Jenkins runs as can use it, on file systems
     * where that can be expressed.
     */
    @NonNull
    static FileAttribute<?>[] ownerOnly() {
        return POSIX
                ? new FileAttribute<?>[] {
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                }
                : new FileAttribute<?>[0];
    }

    /** Replaces the record of an agent, atomically on disk. */
    void write(@NonNull String agentName, @NonNull Record record) throws IOException {
        // XmlFile also synchronizes the directory that the file is in, so a new record survives a crash of the machine.
        new XmlFile(XSTREAM, recordFile(agentName)).write(record);
        records.put(agentName, record);
    }

    /** Deletes the directory of an agent and then its record. */
    void delete(@NonNull String agentName) throws IOException {
        Util.deleteRecursive(directory(agentName));
        Files.deleteIfExists(recordFile(agentName).toPath());
        records.remove(agentName);
    }

    /** Reads the records from disk, replacing what is in memory. Jenkins does this once, when it starts. */
    final void load() {
        records.clear();
        File[] files = root.listFiles(File::isFile);
        if (files == null) {
            return;
        }
        for (File file : files) {
            String fileName = file.getName();
            if (!fileName.endsWith(RECORD_SUFFIX)) {
                continue;
            }
            String agentName = fileName.substring(0, fileName.length() - RECORD_SUFFIX.length());
            if (!isValidName(agentName)) {
                continue;
            }
            try {
                records.put(agentName, read(file));
            } catch (IOException e) {
                // Nothing is known about what the record stands for, so there is nothing to destroy it with.
                LOGGER.log(Level.WARNING, e, () -> "Ignoring " + file + ", which cannot be read");
            }
        }
    }

    private static Record read(File file) throws IOException {
        if (new XmlFile(XSTREAM, file).read() instanceof Record record && record.isComplete()) {
            return record;
        }
        throw new IOException(file + " is not the record of a scripted cloud agent");
    }
}
