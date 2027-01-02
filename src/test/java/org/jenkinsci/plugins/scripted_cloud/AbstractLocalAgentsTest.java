package org.jenkinsci.plugins.scripted_cloud;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Base of tests in which a cloud with one template runs each agent as a process on this machine; see
 * {@link LocalAgents}. Subclasses need {@code @WithJenkins}, and must skip Windows.
 */
abstract class AbstractLocalAgentsTest {

    @TempDir
    private Path tmp;

    protected JenkinsRule r;

    protected LocalAgents agents;

    protected ScriptedCloudAgentTemplate template;

    protected ScriptedCloud cloud;

    @BeforeEach
    void addCloud(JenkinsRule rule) throws Exception {
        r = rule;
        agents = new LocalAgents(tmp);
        template = agents.template("local", "local");
        cloud = TestUtil.addCloud(r, "test", template);
    }

    @AfterEach
    void killAgents() {
        try {
            TestUtil.stopLaunches(r);
        } finally {
            agents.close();
        }
    }
}
