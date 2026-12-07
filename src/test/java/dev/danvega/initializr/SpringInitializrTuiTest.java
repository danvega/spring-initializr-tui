package dev.danvega.initializr;

import dev.danvega.initializr.api.InitializrClient;
import dev.danvega.initializr.api.InitializrMetadata;
import dev.danvega.initializr.model.ProjectConfig;
import dev.danvega.initializr.ui.ExploreScreen;
import dev.danvega.initializr.ui.GenerateScreen;
import dev.danvega.initializr.ui.MainScreen;
import dev.danvega.initializr.util.ConfigStore;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.KeyModifiers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringInitializrTuiTest {

    @TempDir
    Path tempDir;

    private Path workspaceDir;
    private Path configDir;
    private StubInitializrClient client;
    private SpringInitializrTui app;

    @BeforeEach
    void setUp() throws IOException {
        workspaceDir = tempDir.resolve("workspace");
        configDir = tempDir.resolve("config");
        Files.createDirectories(workspaceDir);
        client = new StubInitializrClient(tempDir);
        app = new SpringInitializrTui(client, new ConfigStore(configDir), () -> workspaceDir, List::of);
        app.getConfig().setArtifactId("overwrite-test");

        var emptyMetadata = new InitializrMetadata.Metadata(
                null, null, null, null, null, null, null, null, null, null, null, null, null
        );
        app.setMainScreen(new MainScreen(emptyMetadata, app.getConfig(), List.of()));
        var exploreFiles = new LinkedHashMap<String, String>();
        exploreFiles.put("pom.xml", "<project/>");
        app.setExploreScreen(new ExploreScreen(exploreFiles));
        app.setCurrentScreen(SpringInitializrTui.Screen.MAIN);
    }

    // --- resolveProjectDir & inspectTargetDirectory ---

    @Test
    void resolveProjectDir_rejectsBlankAndTraversalArtifactIds() {
        assertThatThrownBy(() -> SpringInitializrTui.resolveProjectDir(workspaceDir, ""))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> SpringInitializrTui.resolveProjectDir(workspaceDir, "   "))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> SpringInitializrTui.resolveProjectDir(workspaceDir, "."))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> SpringInitializrTui.resolveProjectDir(workspaceDir, ".."))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> SpringInitializrTui.resolveProjectDir(workspaceDir, "nested/app"))
                .isInstanceOf(IOException.class);
    }

    @Test
    void inspectTargetDirectory_classifiesMissingEmptyNonEmptyAndFile() throws IOException {
        Path missing = workspaceDir.resolve("missing");
        assertThat(SpringInitializrTui.inspectTargetDirectory(missing))
                .isEqualTo(SpringInitializrTui.TargetStatus.READY);

        Path emptyDir = Files.createDirectory(workspaceDir.resolve("empty"));
        assertThat(SpringInitializrTui.inspectTargetDirectory(emptyDir))
                .isEqualTo(SpringInitializrTui.TargetStatus.READY);

        Path hiddenFileDir = Files.createDirectory(workspaceDir.resolve("hidden"));
        Files.writeString(hiddenFileDir.resolve(".gitignore"), "target/\n");
        assertThat(SpringInitializrTui.inspectTargetDirectory(hiddenFileDir))
                .isEqualTo(SpringInitializrTui.TargetStatus.NON_EMPTY_DIRECTORY);

        Path regularFile = Files.writeString(workspaceDir.resolve("plain-file"), "content");
        assertThat(SpringInitializrTui.inspectTargetDirectory(regularFile))
                .isEqualTo(SpringInitializrTui.TargetStatus.NOT_A_DIRECTORY);
    }

    // --- extractZip ---

    @Test
    void extractZip_refusesNonEmptyDirectoryWithoutOverwrite() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Path pom = Files.writeString(projectDir.resolve("pom.xml"), "<!-- USER MODIFICATION -->\n");
        Path notes = Files.writeString(projectDir.resolve("user-notes.txt"), "Important user data\n");

        Path zipPath = createProjectZip(Map.of(
                "pom.xml", "<project>fresh</project>",
                "src/main/java/DemoApplication.java", "class DemoApplication {}"
        ));

        assertThatThrownBy(() -> app.extractZip(zipPath, projectDir, false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not empty");

        assertThat(Files.readString(pom)).isEqualTo("<!-- USER MODIFICATION -->\n");
        assertThat(Files.readString(notes)).isEqualTo("Important user data\n");
        assertThat(Files.exists(projectDir.resolve("src/main/java/DemoApplication.java"))).isFalse();
    }

    @Test
    void extractZip_succeedsIntoExistingEmptyDirectoryWithoutOverwrite() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Path zipPath = createProjectZip(Map.of(
                "pom.xml", "<project>fresh</project>",
                "mvnw", "#!/bin/sh\n"
        ));

        app.extractZip(zipPath, projectDir, false);

        assertThat(Files.readString(projectDir.resolve("pom.xml"))).isEqualTo("<project>fresh</project>");
        assertThat(Files.exists(projectDir.resolve("mvnw"))).isTrue();
    }

    @Test
    void extractZip_overwritesMatchingFilesWhenConfirmed() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Path pom = Files.writeString(projectDir.resolve("pom.xml"), "<!-- USER MODIFICATION -->\n");
        Path notes = Files.writeString(projectDir.resolve("user-notes.txt"), "Important user data\n");

        Path zipPath = createProjectZip(Map.of(
                "pom.xml", "<project>fresh</project>"
        ));

        app.extractZip(zipPath, projectDir, true);

        assertThat(Files.readString(pom)).isEqualTo("<project>fresh</project>");
        assertThat(Files.readString(notes)).isEqualTo("Important user data\n");
    }

    // --- TUI generation & confirmation flow ---

    @Test
    void generate_intoNewDirectory_succeedsWithoutConfirmation() {
        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.getActiveGeneration().join();

        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.SUCCESS);
        assertThat(client.downloadCalls.get()).isEqualTo(1);
        assertThat(workspaceDir.resolve("overwrite-test/pom.xml")).exists();
    }

    @Test
    void generate_intoExistingEmptyDirectory_succeedsWithoutConfirmation() throws IOException {
        Files.createDirectory(workspaceDir.resolve("overwrite-test"));

        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.getActiveGeneration().join();

        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.SUCCESS);
        assertThat(client.downloadCalls.get()).isEqualTo(1);
        assertThat(workspaceDir.resolve("overwrite-test/pom.xml")).exists();
    }

    @Test
    void generate_intoNonEmptyDirectory_promptsAndCancelPreservesUserFiles() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Path pom = Files.writeString(projectDir.resolve("pom.xml"), "<!-- USER MODIFICATION -->\n");
        Path notes = Files.writeString(projectDir.resolve("user-notes.txt"), "Important user data\n");

        // Trigger generation from Main screen
        app.handleKeyEvent(KeyEvent.ofChar('g'));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);
        assertThat(client.downloadCalls.get()).isZero();

        // Accidental double 'g' or Enter should NOT cancel or overwrite
        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ENTER));
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);
        assertThat(client.downloadCalls.get()).isZero();

        // Help overlay from confirmation prompt returns to confirmation prompt
        app.handleKeyEvent(KeyEvent.ofChar('?'));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.HELP);
        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ESCAPE));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);

        // Cancelling with 'n' returns to Main screen without downloading or modifying files
        app.handleKeyEvent(KeyEvent.ofChar('n'));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.MAIN);
        assertThat(client.downloadCalls.get()).isZero();
        assertThat(Files.readString(pom)).isEqualTo("<!-- USER MODIFICATION -->\n");
        assertThat(Files.readString(notes)).isEqualTo("Important user data\n");
    }

    @Test
    void generate_fromExploreScreen_cancelWithEscapeReturnsToExploreScreen() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Files.writeString(projectDir.resolve("pom.xml"), "existing");

        app.setCurrentScreen(SpringInitializrTui.Screen.EXPLORE);
        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ENTER));

        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);

        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ESCAPE));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.EXPLORE);
        assertThat(client.downloadCalls.get()).isZero();
    }

    @Test
    void generate_intoNonEmptyDirectory_confirmWithYOverwritesAfterExplicitConsent() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Path pom = Files.writeString(projectDir.resolve("pom.xml"), "<!-- USER MODIFICATION -->\n");
        Path notes = Files.writeString(projectDir.resolve("user-notes.txt"), "Important user data\n");

        app.handleKeyEvent(KeyEvent.ofChar('g'));
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);

        app.handleKeyEvent(KeyEvent.ofChar('y'));
        app.getActiveGeneration().join();

        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.SUCCESS);
        assertThat(client.downloadCalls.get()).isEqualTo(1);
        assertThat(Files.readString(pom)).isEqualTo("<project>generated</project>");
        assertThat(Files.readString(notes)).isEqualTo("Important user data\n");
    }

    @Test
    void generate_whenTargetIsExistingRegularFile_failsWithoutDownloadAndEscReturnsToMain() throws IOException {
        Path conflictFile = Files.writeString(workspaceDir.resolve("overwrite-test"), "user file");

        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.getActiveGeneration().join();

        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.ERROR);
        assertThat(client.downloadCalls.get()).isZero();
        assertThat(Files.readString(conflictFile)).isEqualTo("user file");

        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ESCAPE));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.MAIN);
    }

    @Test
    void generate_whenDirectoryBecomesNonEmptyDuringDownload_abortsExtractionWithoutOverwrite() throws IOException {
        Path projectDir = workspaceDir.resolve("overwrite-test");
        client.onDownload = () -> {
            try {
                Files.createDirectories(projectDir);
                Files.writeString(projectDir.resolve("pom.xml"), "concurrently-created");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };

        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.getActiveGeneration().join();

        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.ERROR);
        assertThat(Files.readString(projectDir.resolve("pom.xml"))).isEqualTo("concurrently-created");
    }

    @Test
    void generate_viaAltGFromInsertMode_rendersAndAllowsQuitOnConfirmOverwrite() throws IOException {
        Path projectDir = Files.createDirectory(workspaceDir.resolve("overwrite-test"));
        Files.writeString(projectDir.resolve("pom.xml"), "existing");

        // Move focus to ARTIFACT and enter vim insert mode
        for (int i = 0; i < 4; i++) {
            app.handleKeyEvent(KeyEvent.ofKey(KeyCode.TAB));
        }
        app.handleKeyEvent(KeyEvent.ofChar('i'));

        app.handleKeyEvent(KeyEvent.ofChar('g', KeyModifiers.ALT));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.GENERATE);
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);
        assertThat(app.render()).isNotNull();

        assertThat(app.handleKeyEvent(KeyEvent.ofChar('q'))).isEqualTo(EventResult.HANDLED);
    }

    @Test
    void generate_retryFromErrorWhenDirIsNonEmpty_promptsAndEscReturnsToOrigin() throws IOException {
        Path projectDir = workspaceDir.resolve("overwrite-test");
        client.onDownload = () -> {
            try {
                Files.createDirectories(projectDir);
                Files.writeString(projectDir.resolve("pom.xml"), "concurrently-created");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };

        app.handleKeyEvent(KeyEvent.ofChar('g'));
        app.getActiveGeneration().join();
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.ERROR);

        client.onDownload = null;
        app.handleKeyEvent(KeyEvent.ofChar('r'));
        assertThat(app.getGenerateScreen().getState()).isEqualTo(GenerateScreen.State.CONFIRM_OVERWRITE);

        app.handleKeyEvent(KeyEvent.ofKey(KeyCode.ESCAPE));
        assertThat(app.getCurrentScreen()).isEqualTo(SpringInitializrTui.Screen.MAIN);
        assertThat(Files.readString(projectDir.resolve("pom.xml"))).isEqualTo("concurrently-created");
    }

    private Path createProjectZip(Map<String, String> entries) throws IOException {
        Path zip = Files.createTempFile(tempDir, "test-project", ".zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return zip;
    }

    private final class StubInitializrClient extends InitializrClient {
        private final Path zipRoot;
        private final AtomicInteger downloadCalls = new AtomicInteger();
        private Runnable onDownload;

        private StubInitializrClient(Path zipRoot) {
            this.zipRoot = zipRoot;
        }

        @Override
        public Path generateProject(ProjectConfig config, Path outputDir) throws IOException {
            downloadCalls.incrementAndGet();
            if (onDownload != null) {
                onDownload.run();
            }
            Path zip = Files.createTempFile(zipRoot, "stub-starter", ".zip");
            try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
                zos.putNextEntry(new ZipEntry("pom.xml"));
                zos.write("<project>generated</project>".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            return zip;
        }
    }
}
