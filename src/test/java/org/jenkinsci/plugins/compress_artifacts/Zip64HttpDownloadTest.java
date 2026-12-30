// SPDX-License-Identifier: MIT
package org.jenkinsci.plugins.compress_artifacts;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.tasks.ArtifactArchiver;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jenkins.model.ArtifactManagerConfiguration;
import jenkins.util.VirtualFile;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;

import static org.jenkinsci.plugins.compress_artifacts.Zip64EntryCountTest.INITIAL_COUNT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class Zip64HttpDownloadTest {
    private static final String UNICODE = "r\u00e9sum\u00e9.txt";

    @Rule public JenkinsRule j = new JenkinsRule();

    private static final class ArchiveSteps extends TestBuilder {
        @Override public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                throws IOException, InterruptedException {
            Zip64EntryCountTest.seed(new File(build.getRootDir(), "archive.zip"));
            FilePath workspace = build.getWorkspace();
            FilePath items = workspace.child("items");
            items.mkdirs();
            items.child("replace.txt").write("first", "UTF-8");
            items.child(UNICODE).write("preserved \u00e9", "UTF-8");
            new ArtifactArchiver("items/*.txt").perform(build, workspace, launcher, listener);

            // This entry must survive the second update even though it is gone from the workspace.
            items.child(UNICODE).delete();
            items.child("replace.txt").write("updated", "UTF-8");
            items.child("last.txt").write("last", "UTF-8");
            new ArtifactArchiver("items/*.txt").perform(build, workspace, launcher, listener);
            return true;
        }
    }

    @Test public void downloadAfterCrossingEntryCountLimit() throws Exception {
        ArtifactManagerConfiguration.get().getArtifactManagerFactories().add(new CompressingArtifactManagerFactory());
        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList().add(new ArchiveSteps());
        FreeStyleBuild build = j.buildAndAssertSuccess(project);
        assertTrue(build.getArtifactManager() instanceof CompressingArtifactManager);
        System.out.println("ZIP64 build=" + build.getResult());

        URI base = j.getURL().toURI().resolve(build.getUrl() + "artifact/items/");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        List<String> failures = new ArrayList<>();
        String lastSeed = Integer.toString(INITIAL_COUNT - 1);
        check(client, base, "0", "items/0", failures);
        check(client, base, lastSeed, "items/" + lastSeed, failures);
        check(client, base, "replace.txt", "updated", failures);
        check(client, base, UNICODE, "preserved \u00e9", failures);
        check(client, base, "last.txt", "last", failures);

        VirtualFile[] children = build.getArtifactManager().root().child("items").list();
        Set<String> names = new HashSet<>();
        for (VirtualFile file : children) {
            names.add(file.getName());
        }
        System.out.println("ZIP64 Jenkins list=" + children.length + " unique=" + names.size());
        assertTrue(failures.toString(), failures.isEmpty());
        assertEquals(INITIAL_COUNT + 3, children.length);
        assertEquals(INITIAL_COUNT + 3, names.size());
        for (int i = 0; i < INITIAL_COUNT; i++) {
            assertTrue("Missing entry " + i, names.contains(Integer.toString(i)));
        }
        assertTrue(names.containsAll(List.of("replace.txt", UNICODE, "last.txt")));
    }

    private static void check(HttpClient client, URI base, String name, String expected, List<String> failures)
            throws Exception {
        URI uri = URI.create(base.resolve(name).toASCIIString());
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).build();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        boolean matches = Arrays.equals(expected.getBytes(StandardCharsets.UTF_8), response.body());
        String result = uri.getRawPath() + " status=" + response.statusCode() + " exact=" + matches;
        System.out.println("ZIP64 HTTP " + result);
        if (response.statusCode() != 200 || !matches) {
            failures.add(result);
        }
    }
}
