// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import hudson.tasks.Fingerprinter;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;
import jenkins.model.ArtifactManagerConfiguration;
import jenkins.util.VirtualFile;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** JENKINS-47748. A successful build can still serve incomplete or incorrect artifacts. */
public class RepeatedPipelineArchiveTest {
    @Rule public JenkinsRule j = new JenkinsRule();

    @Test public void declarativePipelineRetainsBothArchiveSteps() throws Exception {
        String pipeline = String.join("\n",
                "pipeline {",
                "  agent any",
                "  stages {",
                "    stage('Release') {",
                "      steps {",
                "        dir('bin/Release') {",
                "          writeFile file: 'data/results.xml', text: '<results/>', encoding: 'UTF-8'",
                "          writeFile file: 'out/application.txt', text: 'build output', encoding: 'UTF-8'",
                "          writeFile file: 'out/excluded.xml', text: '<excluded/>', encoding: 'UTF-8'",
                "          archiveArtifacts artifacts: 'data/*.xml', fingerprint: true, onlyIfSuccessful: true",
                "          archiveArtifacts artifacts: '**/*', excludes: '**/*.xml', fingerprint: true, onlyIfSuccessful: true",
                "        }",
                "      }",
                "    }",
                "  }",
                "}");
        runAndCheck(pipeline, Map.of("data/results.xml", "<results/>", "out/application.txt", "build output"));
    }

    @Test public void parallelArchivingOnSeparateAgents() throws Exception {
        String first = j.createOnlineSlave().getNodeName();
        String second = j.createOnlineSlave().getNodeName();
        assertNotEquals(first, second);
        String pipeline = String.join("\n",
                "parallel(",
                "  unit: { node('" + first + "') {",
                "    writeFile file: 'unit/result.txt', text: 'unit result', encoding: 'UTF-8'",
                "    archiveArtifacts artifacts: 'unit/*.txt', fingerprint: true, onlyIfSuccessful: true",
                "  } },",
                "  coverage: { node('" + second + "') {",
                "    writeFile file: 'coverage/report.txt', text: 'coverage report', encoding: 'UTF-8'",
                "    archiveArtifacts artifacts: 'coverage/*.txt', fingerprint: true, onlyIfSuccessful: true",
                "  } }",
                ")");
        runAndCheck(pipeline, Map.of("unit/result.txt", "unit result", "coverage/report.txt", "coverage report"));
    }

    private void runAndCheck(String pipeline, Map<String, String> expected) throws Exception {
        ArtifactManagerConfiguration.get().getArtifactManagerFactories().add(new CompressingArtifactManagerFactory());
        WorkflowJob job = j.createProject(WorkflowJob.class, "repeat-archive");
        job.setDefinition(new CpsFlowDefinition(pipeline, true));
        WorkflowRun run = j.buildAndAssertSuccess(job);
        assertTrue(run.getArtifactManager() instanceof CompressingArtifactManager);
        System.out.println(JenkinsRule.getLog(run));

        Set<String> visible = run.getArtifacts().stream().map(a -> a.relativePath)
                .collect(Collectors.toCollection(TreeSet::new));
        Fingerprinter.FingerprintAction fp = run.getAction(Fingerprinter.FingerprintAction.class);
        assertNotNull(fp);
        System.out.println("Visible artifacts: " + visible);
        System.out.println("Recorded fingerprints: " + new TreeSet<>(fp.getRecords().keySet()));

        File[] files = run.getRootDir().listFiles((dir, name) -> name.endsWith(".zip"));
        assertNotNull(files);
        Arrays.sort(files);
        Map<String, byte[]> archived = new HashMap<>();
        for (File file : files) {
            try (ZipFile zip = new ZipFile(file)) {
                for (var entry : java.util.Collections.list(zip.entries())) {
                    String name = entry.getName();
                    try (InputStream stream = zip.getInputStream(entry)) {
                        byte[] bytes = stream.readAllBytes();
                        System.out.println(file.getName() + " " + name + " " + comparison(expected.get(name), bytes));
                        if ("archive.zip".equals(file.getName())) {
                            assertFalse("Duplicate entry " + name, archived.containsKey(name));
                            archived.put(name, bytes);
                        }
                    }
                }
            }
        }

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        Map<String, byte[]> downloaded = new HashMap<>();
        for (String name : new TreeSet<>(expected.keySet())) {
            URI uri = j.getURL().toURI().resolve(run.getUrl() + "artifact/" + name);
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).build();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            System.out.println("Artifact HTTP " + response.statusCode() + " " + name + " "
                    + comparison(expected.get(name), response.body()));
            if (response.statusCode() == 200) {
                downloaded.put(name, response.body());
            }
        }

        assertEquals(expected.keySet(), visible);
        assertEquals(expected.keySet(), archived.keySet());
        assertEquals(expected.keySet(), downloaded.keySet());
        assertEquals(1, files.length);
        assertEquals(expected.size(), fp.getRecords().size());
        VirtualFile root = run.getArtifactManager().root();
        for (String path : expected.keySet()) {
            byte[] bytes = expected.get(path).getBytes(StandardCharsets.UTF_8);
            assertArrayEquals("ZIP " + path, bytes, archived.get(path));
            assertArrayEquals("HTTP " + path, bytes, downloaded.get(path));
            try (InputStream stream = root.child(path).open()) {
                assertArrayEquals("VirtualFile " + path, bytes, stream.readAllBytes());
            }
            String key = path.replace('/', File.separatorChar);
            assertEquals(key, hudson.Util.getDigestOf(expected.get(path)), fp.getRecords().get(key));
        }
        assertFalse(root.child("out/excluded.xml").exists());
    }

    private static String comparison(String expected, byte[] actual) {
        if (expected == null) {
            return "unexpected entry";
        }
        return Arrays.equals(expected.getBytes(StandardCharsets.UTF_8), actual) ? "matches" : "differs";
    }
}
