package org.jenkinsci.plugins.scripted_cloud;

import static org.awaitility.Awaitility.await;

import hudson.model.Queue;
import hudson.model.queue.QueueSorter;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/**
 * Whether an agent is provisioned as soon as a build enters the queue. This needs a Jenkins of its own: there, the
 * first periodic review of the node provisioner is more than a minute away, whereas the other tests have one every
 * second, which makes up for a review that came too early.
 */
class FastProvisioningTest {

    @RegisterExtension
    private final RealJenkinsExtension jenkins = new RealJenkinsExtension();

    @Test
    void provisionsAlthoughQueueIsSlowToListTheBuild() throws Throwable {
        jenkins.then(FastProvisioningTest::provisionsWithSlowQueue);
    }

    private static void provisionsWithSlowQueue(JenkinsRule r) throws Throwable {
        TestUtil.addCloud(r, "test", TestUtil.template("a", "a"));
        r.jenkins.getQueue().setSorter(new SlowSorter());

        TestUtil.configure(r.createFreeStyleProject(), "a", "exit 0").scheduleBuild2(0);

        await().atMost(Duration.ofSeconds(30)).until(() -> !TestUtil.agents(r).isEmpty());
    }

    /** The queue sorts its builds after it has told its listeners of a new one, and before it lists that build. */
    private static class SlowSorter extends QueueSorter {

        @Override
        public void sortBuildableItems(List<Queue.BuildableItem> buildables) {
            if (!buildables.isEmpty()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
