package org.jenkinsci.plugins.scripted_cloud;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

/** Base of tests in which the cloud runs each agent in a container; skipped where Docker is not available. */
abstract class AbstractDockerCloudTest {

    @TempDir
    private Path tmp;

    protected Docker docker;

    @BeforeAll
    static void buildImage() throws Exception {
        Docker.assumeDocker();
        Docker.buildImage();
    }

    @BeforeEach
    void createDocker(TestInfo info) {
        docker = new Docker(getClass().getSimpleName() + "." + info.getDisplayName(), tmp);
        docker.removeContainers();
    }

    @AfterEach
    void removeContainers() {
        docker.removeContainers();
    }
}
