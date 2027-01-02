package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.jenkinsci.plugins.scripted_cloud.TestUtil.template;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.queue.CauseOfBlockage;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.NodeProvisioner;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Calls {@link ScriptedCloud#provision} the way a provisioning strategy does, and checks how many agents it plans.
 *
 * <p>The provision command used here returns at once and starts nothing, so an agent that becomes a node stays
 * "launching" until the test removes it.
 */
@WithJenkins
class ProvisioningTest {

    private JenkinsRule r;

    private ScriptedCloud cloud;

    @BeforeEach
    void beforeEach(JenkinsRule rule) throws Exception {
        r = rule;
        r.jenkins.setNumExecutors(0);
        cloud = new ScriptedCloud("test");
    }

    @AfterEach
    void afterEach() throws Exception {
        for (ScriptedCloudAgent agent : TestUtil.agents(r)) {
            agent.terminate();
        }
        TestUtil.awaitNoRecords();
    }

    /** Keeps the node provisioner out of it: only the test asks the cloud for agents. */
    @TestExtension
    public static class OnlyTheTestProvisions extends CloudProvisioningListener {
        @Override
        public CauseOfBlockage canProvision(Cloud cloud, Cloud.CloudState state, int numExecutors) {
            return new CauseOfBlockage() {
                @Override
                public String getShortDescription() {
                    return "Only the test provisions";
                }
            };
        }
    }

    private void configure(ScriptedCloudAgentTemplate... templates) {
        cloud.setTemplates(List.of(templates));
        r.jenkins.clouds.add(cloud);
    }

    private List<NodeProvisioner.PlannedNode> provision(ScriptedCloud from, @CheckForNull Label label, int excess) {
        return provision(from, new Cloud.CloudState(label, 0), excess);
    }

    private List<NodeProvisioner.PlannedNode> provision(ScriptedCloud from, Cloud.CloudState state, int excess) {
        return new ArrayList<>(from.provision(state, excess));
    }

    /** What the node provisioner does with a planned node whose future is done. */
    private ScriptedCloudAgent addNode(NodeProvisioner.PlannedNode planned) throws Exception {
        ScriptedCloudAgent agent = (ScriptedCloudAgent) planned.future.get();
        r.jenkins.addNode(agent);
        planned.spent();
        await().atMost(Duration.ofSeconds(30))
                .until(() -> agent.toComputer() instanceof ScriptedCloudComputer c && c.isLaunching());
        return agent;
    }

    @Test
    void neverPlansMoreThanAsked() throws Exception {
        configure(template("a", "a"));
        Label a = Label.get("a");

        assertThat(provision(cloud, a, 0), empty());
        assertThat(provision(cloud, a, -1), empty());
        assertThat(provision(cloud, a, 2), hasSize(2));
        assertThat(provision(cloud, a, 1), hasSize(1));
    }

    /** The statistics take these for the same agent only if they have the same ID. */
    @Test
    void plannedNodeAndNodeAndComputerAreTrackedAsOne() throws Exception {
        configure(template("a", "a"));
        Label a = Label.get("a");

        List<NodeProvisioner.PlannedNode> planned = provision(cloud, a, 2);
        assertThat(planned, hasSize(2));
        ProvisioningActivity.Id id =
                assertInstanceOf(TrackedItem.class, planned.get(0)).getId();
        assertNotNull(id);
        assertNotEquals(id, assertInstanceOf(TrackedItem.class, planned.get(1)).getId());

        ScriptedCloudAgent agent = addNode(planned.get(0));
        assertEquals(id, agent.getId());
        assertEquals(id, ((ScriptedCloudComputer) agent.toComputer()).getId());
        assertEquals("test", id.getCloudName());
        assertEquals("a", id.getTemplateName());
        assertEquals(agent.getNodeName(), id.getNodeName());
        assertEquals(agent.getNodeName(), planned.get(0).displayName);
    }

    /** What the first cloud planned is for the strategy to subtract; the second one plans what it is asked for. */
    @Test
    void secondScriptedCloudCoversWhatFirstHasNoRoomFor() throws Exception {
        cloud.setInstanceCap(2);
        configure(template("a", "a"));
        ScriptedCloud second = new ScriptedCloud("second");
        second.setTemplates(List.of(template("a2", "a")));
        r.jenkins.clouds.add(second);
        Label a = Label.get("a");

        assertThat(provision(cloud, a, 5), hasSize(2));
        assertThat(provision(second, new Cloud.CloudState(a, 2), 3), hasSize(3));
    }

    @Test
    void capOfZeroMeansNoAgents() throws Exception {
        ScriptedCloudAgentTemplate first = template("first", "a");
        first.setInstanceCap(0);
        configure(first, template("second", "a"));
        Label a = Label.get("a");

        assertThat(provision(cloud, a, 1).get(0).displayName, startsWith("second-"));
        cloud.setInstanceCap(0);
        assertThat(provision(cloud, a, 1), empty());
        cloud.setInstanceCap(ScriptedCloud.DEFAULT_INSTANCE_CAP);
        assertThat(provision(cloud, a, 1), hasSize(1));
    }

    @Test
    void logsThatCapIsReached() throws Exception {
        cloud.setInstanceCap(2);
        ScriptedCloudAgentTemplate templateA = template("a", "a");
        templateA.setInstanceCap(1);
        configure(templateA, template("b", "b"));
        Label a = Label.get("a");
        Label b = Label.get("b");
        try (LogRecorder logs =
                new LogRecorder().record(ScriptedCloud.class, Level.FINE).capture(100)) {
            assertThat(provision(cloud, a, 3), hasSize(1));
            assertThat(logs.getMessages(), not(hasItem(containsString("reached"))));
            assertThat(provision(cloud, a, 2), empty());
            assertThat(logs.getMessages(), hasItem("test: instance cap of 1 reached for template a"));
            assertThat(provision(cloud, b, 3), hasSize(1));
            assertThat(provision(cloud, b, 2), empty());
            assertThat(logs.getMessages(), hasItem("test: instance cap of 2 reached"));
        }
    }

    @Test
    void servesBuildsWithoutLabel() throws Exception {
        ScriptedCloudAgentTemplate exclusive = template("exclusive", "x");
        ScriptedCloudAgentTemplate normal = template("normal", "y");
        normal.setMode(Node.Mode.NORMAL);
        configure(exclusive, normal);

        List<NodeProvisioner.PlannedNode> planned = provision(cloud, (Label) null, 2);
        assertThat(planned, hasSize(2));
        for (NodeProvisioner.PlannedNode plannedNode : planned) {
            assertThat(plannedNode.displayName, startsWith("normal-"));
        }
    }

    @Test
    void capsCountPlannedAgentsAndNodesAcrossLabels() throws Exception {
        cloud.setInstanceCap(3);
        ScriptedCloudAgentTemplate templateA = template("a", "a");
        templateA.setInstanceCap(2);
        configure(templateA, template("b", "b"));
        Label a = Label.get("a");
        Label b = Label.get("b");

        List<NodeProvisioner.PlannedNode> plannedA = provision(cloud, a, 5);
        assertThat("template cap", plannedA, hasSize(2));
        List<NodeProvisioner.PlannedNode> plannedB = provision(cloud, b, 5);
        assertThat("cloud cap", plannedB, hasSize(1));
        assertThat(provision(cloud, a, 5), empty());
        assertThat(provision(cloud, b, 5), empty());

        List<ScriptedCloudAgent> agents = new ArrayList<>();
        for (NodeProvisioner.PlannedNode planned : List.of(plannedA.get(0), plannedA.get(1), plannedB.get(0))) {
            agents.add(addNode(planned));
        }
        assertThat("as nodes", provision(cloud, a, 5), empty());
        assertThat("as nodes", provision(cloud, b, 5), empty());

        agents.get(0).terminate();
        // Not before the destroy command has succeeded.
        TestUtil.awaitDestroyed(agents.get(0).getNodeName());
        assertThat("room in the cloud and in the template again", provision(cloud, a, 5), hasSize(1));
        assertThat(provision(cloud, b, 5), empty());
    }

    /** What its record is kept for still exists, until the destroy command has succeeded. */
    @Test
    void recordWithoutAgentCountsAgainstCaps() throws Exception {
        cloud.setInstanceCap(2);
        ScriptedCloudAgentTemplate templateA = template("a", "a");
        templateA.setInstanceCap(1);
        configure(templateA, template("b", "b"));
        Label a = Label.get("a");
        Label b = Label.get("b");
        TestUtil.createRecord("a-aaaaa", "test", templateA);
        // Not of this cloud.
        TestUtil.createRecord("a-bbbbb", "other", templateA);

        assertThat("template cap", provision(cloud, a, 1), empty());
        assertThat("cloud cap", provision(cloud, b, 5), hasSize(1));

        AgentStateDirectory.get().delete("a-aaaaa");
        AgentStateDirectory.get().delete("a-bbbbb");
        assertThat(provision(cloud, a, 1), hasSize(1));
    }

    @Test
    void usesNextTemplateWhenFirstIsFull() throws Exception {
        ScriptedCloudAgentTemplate first = template("first", "a");
        first.setInstanceCap(1);
        configure(first, template("second", "a"));
        Label a = Label.get("a");

        List<NodeProvisioner.PlannedNode> planned = provision(cloud, a, 3);
        assertThat(planned, hasSize(1));
        assertThat(planned.get(0).displayName, startsWith("first-"));
        planned = provision(cloud, a, 2);
        assertThat(planned, hasSize(2));
        assertThat(planned.stream().map(p -> p.displayName).toList(), everyItem(startsWith("second-")));
    }

    @Test
    void concurrentCallersNeverExceedCap() throws Exception {
        int labels = 8;
        cloud.setInstanceCap(5);
        ScriptedCloudAgentTemplate[] templates = new ScriptedCloudAgentTemplate[labels];
        for (int i = 0; i < labels; i++) {
            templates[i] = template("t" + i, "l" + i);
        }
        configure(templates);
        ExecutorService executor = Executors.newFixedThreadPool(labels);
        try {
            CyclicBarrier barrier = new CyclicBarrier(labels);
            List<Future<Collection<NodeProvisioner.PlannedNode>>> results = new ArrayList<>();
            for (int i = 0; i < labels; i++) {
                Cloud.CloudState state = new Cloud.CloudState(Label.get("l" + i), 0);
                Callable<Collection<NodeProvisioner.PlannedNode>> call = () -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return cloud.provision(state, 3);
                };
                results.add(executor.submit(call));
            }
            Set<String> names = new HashSet<>();
            for (Future<Collection<NodeProvisioner.PlannedNode>> result : results) {
                Collection<NodeProvisioner.PlannedNode> planned = result.get(60, TimeUnit.SECONDS);
                for (NodeProvisioner.PlannedNode plannedNode : planned) {
                    assertTrue(names.add(plannedNode.displayName), "names are unique");
                }
            }
            assertEquals(5, names.size(), "exactly the cap, although 24 agents were asked for");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void spentPlannedNodeThatNeverBecameNodeFreesItsSlot() throws Exception {
        cloud.setInstanceCap(1);
        configure(template("a", "a"));
        Label a = Label.get("a");

        List<NodeProvisioner.PlannedNode> planned = provision(cloud, a, 2);
        assertThat(planned, hasSize(1));
        assertThat(provision(cloud, a, 2), empty());

        // As when Jenkins fails to add the node.
        planned.get(0).spent();
        assertThat(provision(cloud, a, 2), hasSize(1));
    }
}
