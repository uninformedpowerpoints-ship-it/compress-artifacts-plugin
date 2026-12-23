// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import hudson.Functions;
import hudson.model.Node;
import hudson.plugins.sshslaves.SSHLauncher;
import hudson.slaves.DumbSlave;
import org.jenkinsci.plugins.workflow.ArtifactManagerTest;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

public class DockerArchiveTest {
    @Rule public JenkinsRule j = new JenkinsRule();

    @Test public void archiveAndDeleteOnContainerAgent() throws Exception {
        assumeTrue(Boolean.getBoolean("requireDockerAgent"));

        // In workflow-api 1336, wrapInContainer reads the helper's static image.
        // Calling prepareImage alone leaves it unset and selects a local agent.
        ArtifactManagerTest.doPrepareImage();
        ArtifactManagerTest.artifactArchiveAndDelete(
                j, new CompressingArtifactManagerFactory(), !Functions.isWindows(), null);

        Node agent = j.jenkins.getNode("test-agent");
        assertNotNull("The helper used its local fallback instead of the Docker agent", agent);
        assertTrue(agent instanceof DumbSlave);
        assertTrue(((DumbSlave) agent).getLauncher() instanceof SSHLauncher);
    }
}
