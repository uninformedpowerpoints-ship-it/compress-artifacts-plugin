// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.model.ArtifactManagerConfiguration;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.steps.input.InputAction;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.JenkinsSessionRule;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** JENKINS-47748. Retain, replace and add artifacts after reloading a paused Pipeline. */
public class RestartedPipelineArchiveTest {
    @Rule public JenkinsSessionRule sessions = new JenkinsSessionRule();

    @Test public void archiveAfterControllerRestart() throws Throwable {
        sessions.then(j -> startAndPause(j, ""));
        sessions.then(RestartedPipelineArchiveTest::resumeAndCheck);
    }

    private static final String RETAINED = "reports/r\u00e9sum\u00e9.txt";

    static void startAndPause(JenkinsRule j, String firstNode) throws Exception {
        String pipeline = String.join("\n",
                "node('" + firstNode + "') {",
                "  writeFile file: '" + RETAINED + "', text: 'keep me', encoding: 'UTF-8'",
                "  writeFile file: 'version.txt', text: 'before', encoding: 'UTF-8'",
                "  archiveArtifacts artifacts: '**/*.txt'",
                "  deleteDir()",
                "}",
                "input id: 'Continue', message: 'Resume archiving?'",
                "node {",
                "  writeFile file: 'version.txt', text: 'after', encoding: 'UTF-8'",
                "  writeFile file: 'added.txt', text: 'new', encoding: 'UTF-8'",
                "  archiveArtifacts artifacts: '**/*.txt'",
                "}");
        ArtifactManagerConfiguration.get().getArtifactManagerFactories().add(new CompressingArtifactManagerFactory());
        WorkflowJob job = j.createProject(WorkflowJob.class, "resume");
        job.setDefinition(new CpsFlowDefinition(pipeline, true));
        WorkflowRun run = job.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Resume archiving?", run);
        assertTrue(run.isBuilding());
        assertNotNull(run.getAction(InputAction.class).getExecution("Continue"));
        verifyFirstBatch(j, run);
    }

    static void resumeAndCheck(JenkinsRule j) throws Exception {
        WorkflowRun run = j.jenkins.getItemByFullName("resume", WorkflowJob.class).getBuildByNumber(1);
        assertTrue(run.isBuilding());
        verifyFirstBatch(j, run);
        run.getAction(InputAction.class).getExecution("Continue").proceed(null);
        j.assertBuildStatusSuccess(j.waitForCompletion(run));
        System.out.println("Resumed build result: " + run.getResult());

        HttpResponse<byte[]> kept = download(j, run, RETAINED);
        HttpResponse<byte[]> replaced = download(j, run, "version.txt");
        HttpResponse<byte[]> added = download(j, run, "added.txt");
        assertContent(kept, "keep me");
        assertContent(replaced, "after");
        assertContent(added, "new");
        assertEquals(Set.of(RETAINED, "version.txt", "added.txt"),
                run.getArtifacts().stream().map(a -> a.relativePath).collect(Collectors.toSet()));
        assertEquals(0, run.getRootDir().list((dir, name) -> name.endsWith(".writing.zip")).length);
    }

    private static void verifyFirstBatch(JenkinsRule j, WorkflowRun run) throws Exception {
        assertTrue(run.getArtifactManager() instanceof CompressingArtifactManager);
        assertTrue(new File(run.getRootDir(), "archive.zip").isFile());
        assertContent(download(j, run, RETAINED), "keep me");
        assertContent(download(j, run, "version.txt"), "before");
    }

    private static HttpResponse<byte[]> download(JenkinsRule j, WorkflowRun run, String name) throws Exception {
        URI uri = j.getURL().toURI().resolve(run.getUrl() + "artifact/" + name);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        System.out.println("Artifact HTTP " + response.statusCode() + " " + uri.toASCIIString()
                + (response.statusCode() == 200 ? " " + new String(response.body(), StandardCharsets.UTF_8) : ""));
        return response;
    }

    private static void assertContent(HttpResponse<byte[]> response, String expected) {
        assertEquals(response.uri().toString(), 200, response.statusCode());
        assertArrayEquals(response.uri().toString(), expected.getBytes(StandardCharsets.UTF_8), response.body());
    }
}
