/*
 * To change this template, choose Tools | Templates
 * and open the template in the editor.
 */
package org.jenkinsci.plugins.scripted_cloud;

import hudson.Extension;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.Failure;
import hudson.model.Label;
import hudson.model.Slave;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.slaves.SlaveComputer;
import hudson.util.FormValidation;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;


class ServiceInstance {
}

class VirtualMachineSnapshot {
	
}

class VirtualMachine {
	
}

class VirtualMachineSnapshotTree {
	
}

class ManagedObjectReference {
	
}
/**
 *
 * @author Admin
 */
public class scriptedCloud extends Cloud {

    private final String vsHost;
    private String    startScriptFile;
    private String    stopScriptFile;
    
    private static java.util.logging.Logger VSLOG = java.util.logging.Logger.getLogger("scripted-cloud");
    private static void InternalLog(Slave slave, SlaveComputer slaveComputer, TaskListener listener, String format, Object... args)
    {
        String s = "";
        if (slave != null)
            s = String.format("[%s] ", slave.getNodeName());
        if (slaveComputer != null)
            s = String.format("[%s] ", slaveComputer.getName());
        s += args == null ? format : String.format(format, args);
        s = s + "\n";
        if (listener != null)
            listener.getLogger().print(s);
        VSLOG.log(Level.INFO, s);
    }
    public static void Log(String msg) {
        InternalLog(null, null, null, msg, null);
    }
    public static void Log(String format, Object... args) {
        InternalLog(null, null, null, format, args);
    }            
    public static void Log(TaskListener listener, String msg) {
        InternalLog(null, null, listener, msg, null);
    }
    public static void Log(TaskListener listener, String format, Object... args) {
        InternalLog(null, null, listener, format, args);
    }
    public static void Log(Slave slave, TaskListener listener, String msg) {
        InternalLog(slave, null, listener, msg, null);
    }
    public static void Log(Slave slave, TaskListener listener, String format, Object... args) {
        InternalLog(slave, null, listener, format, args);
    }
    public static void Log(SlaveComputer slave, TaskListener listener, String msg) {
        InternalLog(null, slave, listener, msg, null);
    }
    public static void Log(SlaveComputer slave, TaskListener listener, String format, Object... args) {
        InternalLog(null, slave, listener, format, args);
    }

    @DataBoundConstructor
    public scriptedCloud(String name, String vsHost, String startScriptFile, String stopScriptFile) {
        super(Util.fixEmptyAndTrim(name));
        Log("STARTTING SCRIPTED CLOUD");
        this.startScriptFile = startScriptFile;
        this.stopScriptFile = stopScriptFile;
        this.vsHost = vsHost;
    }
    
    public String getVsHost() {
        return vsHost;
    }

    public void setStopScriptFile(String scriptPath) {
        stopScriptFile = scriptPath;
    }
    
    public String getStopScriptFile() {
        return stopScriptFile;
    }
    public void setStartScriptFile(String scriptPath) {
        startScriptFile = scriptPath;
    }
    public String getStartScriptFile() {
        return startScriptFile;
    }

    @Override
    public boolean canProvision(Label label) {
        return false;
    }

    @Override
    public Collection<PlannedNode> provision(Label label, int excessWorkload) {
        return Collections.emptySet();
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        sb.append("scriptedCloud");
        sb.append(" {Name='").append(name).append('\'');
        sb.append('}');
        return sb.toString();
    }

    public ServiceInstance getSI()
            throws Exception {
        ServiceInstance si = new ServiceInstance();
        return si;
    }

    public synchronized Boolean canMarkVMOnline(String slaveName, String vmName) {
        return Boolean.TRUE;
    }
    
    public synchronized Boolean markVMOnline(String slaveName, String vmName) {
        return Boolean.TRUE;
    }

    public synchronized void markVMOffline(String slaveName, String vmName) {
    }

    public VirtualMachineSnapshot getSnapshotInTree(
            VirtualMachine vm, String snapName) throws Exception {
        if (vm == null || snapName == null) {
            return null;
        }
        return null;
    }

    public ManagedObjectReference findSnapshotInTree(
            VirtualMachineSnapshotTree[] snapTree, String snapName) {
        return null;
    }

    @Override
    public DescriptorImpl getDescriptor() {
        return (DescriptorImpl) super.getDescriptor();
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<Cloud> {

        public final ConcurrentMap<String, scriptedCloud> hypervisors = new ConcurrentHashMap<String, scriptedCloud>();
        private String vsHost;

        @Override
        public String getDisplayName() {
            return "scripted Cloud";
        }

        @Override
        public boolean configure(StaplerRequest2 req, JSONObject o)
                throws FormException {
            vsHost = o.getString("vsHost");
            save();
            return super.configure(req, o);
        }

        @POST
        public FormValidation doCheckName(@QueryParameter String value) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            try {
                Jenkins.checkGoodName(Util.fixEmptyAndTrim(value));
                return FormValidation.ok();
            } catch (Failure e) {
                return FormValidation.error(e.getMessage());
            }
        }

        /**
         * For UI.
         */
        @POST
        public FormValidation doTestConnection(
                @QueryParameter String name) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            try {
                /* We know that these objects are not null */
                if (name.length() == 0) {
                    return FormValidation.error("scripted Host is not specified");
                }
                ServiceInstance si = new ServiceInstance();                
                return FormValidation.ok("Connected successfully");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }
}
