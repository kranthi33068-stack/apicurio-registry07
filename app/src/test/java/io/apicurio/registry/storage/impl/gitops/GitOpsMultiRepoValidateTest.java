package io.apicurio.registry.storage.impl.gitops;

import io.apicurio.registry.cdi.Current;
import io.apicurio.registry.storage.RegistryStorage;
import io.apicurio.registry.storage.util.GitopsMultiRepoTestProfile;
import io.apicurio.registry.util.JsonObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A dry-run must validate the selected checkout together with the other configured
 * repositories, as a normal load does (#11647).
 */
@QuarkusTest
@TestProfile(GitopsMultiRepoTestProfile.class)
public class GitOpsMultiRepoValidateTest {

    private static final String VALIDATE_PATH = "/apis/registry/v3/admin/gitops/validate";

    @Inject
    GitOpsValidationTaskManager taskManager;

    @Inject
    @Current
    RegistryStorage storage;

    @BeforeEach
    void setUp() {
        taskManager.removeAllTasks();
        GitMultiRepoTestManager.getRepoA().load("git/multi-repo-a");
        GitMultiRepoTestManager.getRepoB().load("git/multi-repo-b");
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertEquals(Set.of("widget", "gadget"), withContext(() -> storage.getArtifactIds(100))));
    }

    @Test
    void dryRunFailsWhenCheckoutConflictsWithAnotherRepository() throws Exception {
        // conflict-b redefines alpha:widget, which repo-a already defines. Valid alone, not combined.
        String taskId = createTask("repo-b");
        simulateSidecarFetchWithData(taskId, "git/conflict-b");

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                given().get(VALIDATE_PATH + "/" + taskId).then().statusCode(200)
                        .body("state", equalTo("completed"))
                        .body("result", equalTo("failure"))
                        .body("errors.detail", hasItem(containsString("multiple sources"))));

        // A dry-run never changes what is served
        assertEquals(Set.of("widget", "gadget"), withContext(() -> storage.getArtifactIds(100)));
    }

    @Test
    void dryRunValidatesCheckoutTogetherWithOtherRepositories() throws Exception {
        String taskId = createTask("repo-b");
        simulateSidecarFetchWithData(taskId, "git/multi-repo-b");

        // Both repositories are part of the candidate: widget (repo-a) and gadget (checkout)
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                given().get(VALIDATE_PATH + "/" + taskId).then().statusCode(200)
                        .body("state", equalTo("completed"))
                        .body("result", equalTo("success"))
                        .body("artifactCount", equalTo(2)));
    }

    private String createTask(String repoId) {
        String taskId = given().contentType("application/json")
                .body("""
                        {"type": "pull", "repoId": "%s", "ref": "main"}
                        """.formatted(repoId))
                .post(VALIDATE_PATH).then().statusCode(200)
                .extract().path("taskId").toString();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertNotEquals("pending",
                        given().get(VALIDATE_PATH + "/" + taskId).then().extract().path("state").toString()));
        return taskId;
    }

    /** Simulates the sidecar: puts the test data in a git checkout and marks the fetch as done. */
    private void simulateSidecarFetchWithData(String taskId, String dataSource) throws Exception {
        String localName = new ValidationTaskId(taskId).localFileName();
        Path validateDir = Path.of(GitMultiRepoTestManager.getRepoA().getGitRepoUrl())
                .getParent().resolve("validate");
        Path checkoutDir = validateDir.resolve(localName).resolve("repo");
        Files.createDirectories(checkoutDir);

        Path sourcePath = Path.of(Thread.currentThread().getContextClassLoader()
                .getResource(dataSource).toURI());
        try (Git git = Git.init().setDirectory(checkoutDir.toFile()).setInitialBranch("main").call()) {
            org.apache.commons.io.FileUtils.copyDirectory(sourcePath.toFile(), checkoutDir.toFile());
            git.add().addFilepattern(".").call();
            git.commit().setMessage("test data").call();
        }

        Path requestFile = validateDir.resolve(localName + ".json");
        var request = JsonObjectMapper.MAPPER.readValue(requestFile.toFile(), ValidationRequest.class);
        request.setStatus(ValidationRequest.Status.builder()
                .state(SidecarState.FETCHED)
                .checkoutPath("repo")
                .completedAt(Instant.now().toString())
                .build());
        JsonObjectMapper.MAPPER.writerWithDefaultPrettyPrinter().writeValue(requestFile.toFile(), request);
    }

    @ActivateRequestContext
    public <T> T withContext(Supplier<T> supplier) {
        return supplier.get();
    }
}
