// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.plugins.sshslaves.SSHLauncher;
import hudson.remoting.Channel;
import hudson.slaves.DumbSlave;
import hudson.slaves.OfflineCause;
import java.util.concurrent.TimeUnit;
import org.jenkinsci.plugins.workflow.ArtifactManagerTest;
import org.jenkinsci.test.acceptance.docker.DockerImage;
import org.jenkinsci.test.acceptance.docker.fixtures.JavaContainer;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** JENKINS-47748. An ephemeral worker may disappear between two archive steps. */
public class DepartedAgentArchiveTest {
    @Rule public JenkinsRule j = new JenkinsRule();

    @Test public void archiveAfterAgentDeparture() throws Exception {
        DumbSlave agent;
        Channel channel;
        if (Boolean.getBoolean("requireDockerAgent")) {
            DockerImage image = ArtifactManagerTest.prepareImage();
            assertNotNull("Docker agent required", image);
            try (JavaContainer container = image.start(JavaContainer.class).start()) {
                // The workflow-api JavaContainer fixture exposes its test account on loopback.
                String id = "archive-fixture";
                SystemCredentialsProvider.getInstance().getCredentials().add(
                        new UsernamePasswordCredentialsImpl(CredentialsScope.SYSTEM, id, null, "test", "test"));
                agent = new DumbSlave("archive-source", "/home/test/slave",
                        new SSHLauncher(container.ipBound(22), container.port(22), id));
                j.jenkins.addNode(agent);
                j.waitOnline(agent);
                channel = archiveFirstBatch(agent);
                System.out.println("First batch verified. Closing the Docker agent while still connected.");
            }
        } else {
            agent = j.createOnlineSlave();
            channel = archiveFirstBatch(agent);
            System.out.println("First batch verified. Disconnecting the local agent.");
            agent.getComputer().disconnect(new OfflineCause.ByCLI("Test agent retired")).get(30, TimeUnit.SECONDS);
        }

        channel.join(TimeUnit.SECONDS.toMillis(30));
        assertTrue("Original channel still open", channel.isClosingOrClosed());
        j.jenkins.removeNode(agent);
        System.out.println("First agent gone. Rechecking downloads and resuming the Pipeline.");
        RestartedPipelineArchiveTest.resumeAndCheck(j);
    }

    private Channel archiveFirstBatch(DumbSlave agent) throws Exception {
        Channel channel = agent.getComputer().getChannel();
        assertNotNull(channel);
        RestartedPipelineArchiveTest.startAndPause(j, agent.getNodeName());
        assertTrue("First agent disconnected during archive", agent.getComputer().isOnline());
        return channel;
    }
}
