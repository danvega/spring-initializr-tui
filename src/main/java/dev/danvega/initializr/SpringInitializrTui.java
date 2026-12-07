package dev.danvega.initializr;

import dev.danvega.initializr.api.InitializrClient;
import dev.danvega.initializr.api.InitializrMetadata;
import dev.danvega.initializr.model.ProjectConfig;
import dev.danvega.initializr.ui.*;
import dev.danvega.initializr.util.ConfigStore;
import dev.danvega.initializr.util.IdeLauncher;
import dev.danvega.initializr.util.PosixHook;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.toolkit.app.ToolkitApp;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.nio.file.attribute.PosixFilePermission;

import static dev.tamboui.toolkit.Toolkit.*;

/**
 * Spring Initializr TUI — main application.
 * Interactive terminal client for start.spring.io built with TamboUI.
 */
public class SpringInitializrTui extends ToolkitApp {

    enum Screen { SPLASH, MAIN, EXPLORE, GENERATE, HELP, THEME }

    enum TargetStatus { READY, NON_EMPTY_DIRECTORY, NOT_A_DIRECTORY }

    private volatile Screen currentScreen = Screen.SPLASH;
    private Screen previousScreen = Screen.MAIN;
    private volatile Screen generationOriginScreen = Screen.MAIN;
    private final InitializrClient client;
    private final ConfigStore configStore;
    private final Supplier<Path> outputDirSupplier;
    private final Supplier<List<IdeLauncher.DetectedIde>> ideDetector;
    private final ProjectConfig config = new ProjectConfig();
    private final GenerateScreen generateScreen = new GenerateScreen();
    private final HelpScreen helpScreen = new HelpScreen();
    private final ThemeScreen themeScreen = new ThemeScreen();

    private volatile CompletableFuture<Void> activeGeneration = CompletableFuture.completedFuture(null);

    public SpringInitializrTui() {
        this(new InitializrClient(), new ConfigStore(), () -> Path.of("").toAbsolutePath(), IdeLauncher::detectIdes);
    }

    SpringInitializrTui(InitializrClient client, ConfigStore configStore,
                        Supplier<Path> outputDirSupplier,
                        Supplier<List<IdeLauncher.DetectedIde>> ideDetector) {
        this.client = client;
        this.configStore = configStore;
        this.outputDirSupplier = outputDirSupplier;
        this.ideDetector = ideDetector;
    }

    private volatile InitializrMetadata.Metadata metadata;
    private volatile MainScreen mainScreen;
    private volatile ExploreScreen exploreScreen;

    private volatile double splashProgress = 0.0;
    private volatile String splashMessage = "Connecting to start.spring.io...";

    // Post-generate hook: stored before quit(), executed after run() returns
    private volatile String pendingHookCommand;
    private volatile Path pendingHookDir;

    // "Open in Terminal" — print cd command after TUI exits
    private volatile Path pendingTerminalDir;

    private boolean vimInsertMode = false;

    @Override
    protected void onStart() {
        ThemeManager.setTheme(configStore.load().getTheme());

        CompletableFuture.runAsync(() -> {
            try {
                splashProgress = 0.3;
                splashMessage = "Fetching metadata...";

                metadata = client.fetchMetadata();

                splashProgress = 0.7;
                splashMessage = "Loading dependencies...";

                config.applyDefaults(metadata);

                var prefs = configStore.load();
                config.setProjectType(prefs.getLastProjectType());
                config.setLanguage(prefs.getLastLanguage());
                config.setJavaVersion(prefs.getLastJavaVersion());
                config.setGroupId(prefs.getLastGroupId());
                config.setPackaging(prefs.getLastPackaging());
                config.setApplicationFormat(prefs.getLastApplicationFormat());

                mainScreen = new MainScreen(metadata, config, prefs.recentDependencies());

                splashProgress = 1.0;
                splashMessage = "";

                Thread.sleep(1000);

                currentScreen = Screen.MAIN;
            } catch (Exception e) {
                splashMessage = "Failed to connect: " + e.getMessage();
            }
        });
    }

    @Override
    protected Element render() {
        Element content = switch (currentScreen) {
            case SPLASH -> new SplashScreen(splashProgress, splashMessage).render();
            case MAIN -> mainScreen != null ? mainScreen.render() : text("Loading...").fg(ThemeManager.current().primary());
            case EXPLORE -> exploreScreen != null ? renderExploreScreen() : text("Loading...").fg(ThemeManager.current().primary());
            case GENERATE -> generateScreen.render();
            case THEME -> themeScreen.render();
            case HELP -> helpScreen.render();
        };

        return column(content)
                .id("root")
                .focusable()
                .onKeyEvent(this::handleKeyEvent);
    }

    EventResult handleKeyEvent(KeyEvent event) {
        boolean typingInThemeSearch = currentScreen == Screen.THEME && event.isChar('q');
        if (event.isQuit() && !isTextFieldFocused() && !typingInThemeSearch) {
            quit();
            return EventResult.HANDLED;
        }

        return switch (currentScreen) {
            case SPLASH -> EventResult.UNHANDLED;
            case MAIN -> handleMainScreenKey(event);
            case EXPLORE -> handleExploreScreenKey(event);
            case GENERATE -> handleGenerateScreenKey(event);
            case HELP -> handleHelpScreenKey(event);
            case THEME -> handleThemeScreenKey(event);
        };
    }

    private EventResult handleMainScreenKey(KeyEvent event) {
        if (mainScreen == null) return EventResult.UNHANDLED;

        // Search mode handling
        if (mainScreen.isSearchMode()) {
            if (event.code() == KeyCode.ESCAPE) {
                mainScreen.exitSearchMode();
                return EventResult.HANDLED;
            }
            if (event.isDeleteBackward()) {
                mainScreen.deleteSearchChar();
                return EventResult.HANDLED;
            }
            if (event.isConfirm()) {
                mainScreen.toggleDependency();
                return EventResult.HANDLED;
            }
            if (event.isUp() || (event.hasCtrl() && event.isCharIgnoreCase('p'))) {
                mainScreen.getDependencyPicker().moveUp();
                return EventResult.HANDLED;
            }
            if (event.isDown() || (event.hasCtrl() && event.isCharIgnoreCase('n'))) {
                mainScreen.getDependencyPicker().moveDown();
                return EventResult.HANDLED;
            }
            // Any printable character goes into search
            char c = event.character();
            if (c >= 32 && c < 127) {
                mainScreen.appendSearchChar(c);
                return EventResult.HANDLED;
            }
            return EventResult.UNHANDLED;
        }

        // Esc — exit insert mode (before quit check steals it)
        if (event.isCancel() && vimInsertMode) {
            setInsertMode(false);
            return EventResult.HANDLED;
        }

        // i — enter insert mode when on a text field in normal mode
        if (event.isChar('i') && !vimInsertMode && isOnTextFieldArea()) {
            setInsertMode(true);
            return EventResult.HANDLED;
        }

        // t — Show Theme Screen
        if (event.isChar('t') && !isTextFieldFocused()) {
            previousScreen = currentScreen;
            currentScreen = Screen.THEME;
            themeScreen.reset();
            return EventResult.HANDLED;
        }

        // ? — Show help
        if (event.isChar('?') && !isTextFieldFocused()) {
            previousScreen = currentScreen;
            currentScreen = Screen.HELP;
            return EventResult.HANDLED;
        }

        // Alt+G or 'g' (when not editing text) — Generate
        if ((event.hasAlt() && event.isCharIgnoreCase('g'))
                || (event.isChar('g') && !isTextFieldFocused())) {
            startGeneration();
            return EventResult.HANDLED;
        }

        // Alt+E or 'e' (when not editing text) — Explore
        if ((event.hasAlt() && event.isCharIgnoreCase('e'))
                || (event.isChar('e') && !isTextFieldFocused())) {
            startExplore();
            return EventResult.HANDLED;
        }

        // x — Clear all dependencies (when not in a text field)
        if (event.isChar('x') && !isTextFieldFocused()) {
            mainScreen.clearDependencies();
            return EventResult.HANDLED;
        }

        // c — Cycle category filter (when not in a text field)
        if (event.isChar('c') && !isTextFieldFocused()) {
            mainScreen.cycleCategory();
            return EventResult.HANDLED;
        }

        // / — Enter search mode
        if (event.isChar('/')) {
            mainScreen.enterSearchMode();
            return EventResult.HANDLED;
        }

        // Tab / Shift+Tab — Navigate focus (check both semantic and direct key)
        if (event.isFocusNext() || event.isKey(KeyCode.TAB)) {
            setInsertMode(false);
            if (event.hasShift()) {
                mainScreen.focusPrevious();
            } else {
                mainScreen.focusNext();
            }
            return EventResult.HANDLED;
        }
        if (event.isFocusPrevious()) {
            setInsertMode(false);
            mainScreen.focusPrevious();
            return EventResult.HANDLED;
        }

        // Arrow up — auto-insert when landing on a text field
        if (event.isUp()) {
            if (mainScreen.getFocusArea() == MainScreen.FocusArea.DEPENDENCIES) {
                if (mainScreen.getDependencyPicker().isAtTop()) {
                    mainScreen.focusPrevious();
                    setInsertMode(isOnTextFieldArea());
                } else {
                    mainScreen.getDependencyPicker().moveUp();
                }
            } else {
                mainScreen.focusPrevious();
                setInsertMode(isOnTextFieldArea());
            }
            return EventResult.HANDLED;
        }
        // Vim k — stay in normal mode (no auto-insert)
        if (event.isCharIgnoreCase('k') && !isTextFieldFocused()) {
            if (mainScreen.getFocusArea() == MainScreen.FocusArea.DEPENDENCIES) {
                if (mainScreen.getDependencyPicker().isAtTop()) {
                    mainScreen.focusPrevious();
                    setInsertMode(false);
                } else {
                    mainScreen.getDependencyPicker().moveUp();
                }
            } else {
                mainScreen.focusPrevious();
                setInsertMode(false);
            }
            return EventResult.HANDLED;
        }
        // Arrow down + Enter-on-text-field — auto-insert when landing on a text field
        if (event.isDown() || (event.isConfirm() && isTextFieldFocused())) {
            if (mainScreen.getFocusArea() == MainScreen.FocusArea.DEPENDENCIES) {
                mainScreen.getDependencyPicker().moveDown();
            } else {
                mainScreen.focusNext();
                setInsertMode(isOnTextFieldArea());
            }
            return EventResult.HANDLED;
        }
        // Vim j — stay in normal mode (no auto-insert)
        if (event.isCharIgnoreCase('j') && !isTextFieldFocused()) {
            if (mainScreen.getFocusArea() == MainScreen.FocusArea.DEPENDENCIES) {
                mainScreen.getDependencyPicker().moveDown();
            } else {
                mainScreen.focusNext();
                setInsertMode(false);
            }
            return EventResult.HANDLED;
        }
        if (event.isLeft() || (event.isCharIgnoreCase('h') && !isTextFieldFocused())) {
            mainScreen.cycleOption(-1);
            return EventResult.HANDLED;
        }
        if (event.isRight() || (event.isCharIgnoreCase('l') && !isTextFieldFocused())) {
            mainScreen.cycleOption(1);
            return EventResult.HANDLED;
        }

        // Space — Toggle dependency (only when not editing a text field)
        if (event.isChar(' ') && !isTextFieldFocused()) {
            mainScreen.toggleDependency();
            return EventResult.HANDLED;
        }

        // Enter — Toggle dependency or confirm
        if (event.isConfirm()) {
            if (mainScreen.getFocusArea() == MainScreen.FocusArea.DEPENDENCIES) {
                mainScreen.toggleDependency();
            }
            return EventResult.HANDLED;
        }

        // Backspace — Delete char in text fields
        if (event.isDeleteBackward()) {
            mainScreen.handleBackspace();
            return EventResult.HANDLED;
        }

        // Character input for text fields
        if (isTextFieldFocused()) {
            char c = event.character();
            if (c >= 32 && c < 127) {
                mainScreen.handleChar(c);
                return EventResult.HANDLED;
            }
        }

        return EventResult.UNHANDLED;
    }

    private EventResult handleExploreScreenKey(KeyEvent event) {
        if (event.isChar('?')) {
            previousScreen = currentScreen;
            currentScreen = Screen.HELP;
            return EventResult.HANDLED;
        }
        if (event.isCancel()) {
            currentScreen = Screen.MAIN;
            return EventResult.HANDLED;
        }
        if (event.isLeft() || event.isCharIgnoreCase('h')) {
            exploreScreen.previousFile();
            return EventResult.HANDLED;
        }
        if (event.isRight() || event.isCharIgnoreCase('l')) {
            exploreScreen.nextFile();
            return EventResult.HANDLED;
        }
        if (event.isUp() || event.isCharIgnoreCase('k')) {
            exploreScreen.scrollUp();
            return EventResult.HANDLED;
        }
        if (event.isDown() || event.isCharIgnoreCase('j')) {
            exploreScreen.scrollDown();
            return EventResult.HANDLED;
        }
        if (event.isPageUp() || (event.hasCtrl() && event.isCharIgnoreCase('u'))) {
            exploreScreen.pageUp();
            return EventResult.HANDLED;
        }
        if (event.isPageDown() || (event.hasCtrl() && event.isCharIgnoreCase('d'))) {
            exploreScreen.pageDown();
            return EventResult.HANDLED;
        }
        if (event.isConfirm()) {
            startGeneration();
            return EventResult.HANDLED;
        }
        return EventResult.UNHANDLED;
    }

    private EventResult handleGenerateScreenKey(KeyEvent event) {
        if (event.isChar('?')) {
            previousScreen = currentScreen;
            currentScreen = Screen.HELP;
            return EventResult.HANDLED;
        }
        if (generateScreen.getState() == GenerateScreen.State.CONFIRM_OVERWRITE) {
            if (event.isCharIgnoreCase('y')) {
                startGeneration(true);
                return EventResult.HANDLED;
            }
            if (event.isCharIgnoreCase('n') || event.isCancel()) {
                currentScreen = generationOriginScreen;
                return EventResult.HANDLED;
            }
            return EventResult.UNHANDLED;
        }
        if (generateScreen.getState() == GenerateScreen.State.SUCCESS) {
            if (event.isUp() || event.isCharIgnoreCase('k')) {
                generateScreen.moveIdeUp();
                return EventResult.HANDLED;
            }
            if (event.isDown() || event.isCharIgnoreCase('j')) {
                generateScreen.moveIdeDown();
                return EventResult.HANDLED;
            }
            if (event.isConfirm()) {
                launchIde();
                return EventResult.HANDLED;
            }
            if (event.isChar('g')) {
                currentScreen = Screen.MAIN;
                return EventResult.HANDLED;
            }
        }
        if (generateScreen.getState() == GenerateScreen.State.ERROR) {
            if (event.isChar('r')) {
                startGeneration();
                return EventResult.HANDLED;
            }
            if (event.isCancel()) {
                currentScreen = generationOriginScreen;
                return EventResult.HANDLED;
            }
        }
        return EventResult.UNHANDLED;
    }

    private EventResult handleHelpScreenKey(KeyEvent event) {
        if (event.isCancel() || event.isChar('?')) {
            currentScreen = previousScreen;
            return EventResult.HANDLED;
        }
        return EventResult.UNHANDLED;
    }

    private EventResult handleThemeScreenKey(KeyEvent event) {
        if (event.isCancel()) {
            currentScreen = previousScreen;
            return EventResult.HANDLED;
        }
        return EventResult.UNHANDLED;
    }

    private boolean isOnTextFieldArea() {
        return mainScreen != null && switch (mainScreen.getFocusArea()) {
            case GROUP, ARTIFACT, NAME, DESCRIPTION -> true;
            default -> false;
        };
    }

    private boolean isTextFieldFocused() {
        if (currentScreen != Screen.MAIN || mainScreen == null) return false;
        // Suppress global shortcuts while searching (#15) or while editing a
        // text field in vim insert mode (#18).
        return mainScreen.isSearchMode() || (vimInsertMode && isOnTextFieldArea());
    }

    private void setInsertMode(boolean mode) {
        vimInsertMode = mode;
        mainScreen.setInsertMode(mode);
    }

    private static final Set<String> SKIP_EXTENSIONS = Set.of(
            ".jar", ".class", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".exe", ".bin"
    );

    private static final Set<String> SKIP_FILES = Set.of(
            "mvnw", "mvnw.cmd", "gradlew", "gradlew.bat"
    );

    private void startExplore() {
        CompletableFuture.runAsync(() -> {
            try {
                byte[] zipBytes = client.fetchProjectZip(config);
                var files = extractZipToMap(zipBytes, config.getProjectType());
                exploreScreen = new ExploreScreen(files);
                currentScreen = Screen.EXPLORE;
            } catch (Exception e) {
                splashMessage = "Explore failed: " + e.getMessage();
            }
        });
    }

    private LinkedHashMap<String, String> extractZipToMap(byte[] zipBytes, String projectType) throws IOException {
        // Determine the build file name to put first
        String buildFileName = switch (projectType) {
            case "gradle-project" -> "build.gradle";
            case "gradle-project-kotlin" -> "build.gradle.kts";
            default -> "pom.xml";
        };

        var allFiles = new TreeMap<String, String>();
        String buildFileContent = null;
        String buildFileKey = null;

        try (var zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;

                String name = entry.getName();
                // Strip leading directory (e.g., "demo/pom.xml" -> "pom.xml")
                int slash = name.indexOf('/');
                String relativeName = slash >= 0 ? name.substring(slash + 1) : name;
                if (relativeName.isEmpty()) continue;

                // Skip binary files and wrapper scripts
                String simpleName = relativeName.contains("/")
                        ? relativeName.substring(relativeName.lastIndexOf('/') + 1)
                        : relativeName;
                if (SKIP_FILES.contains(simpleName)) continue;
                boolean skip = false;
                for (String ext : SKIP_EXTENSIONS) {
                    if (simpleName.toLowerCase().endsWith(ext)) { skip = true; break; }
                }
                if (skip) continue;

                String content = new String(zis.readAllBytes(), StandardCharsets.UTF_8);

                if (simpleName.equals(buildFileName)) {
                    buildFileKey = relativeName;
                    buildFileContent = content;
                } else {
                    allFiles.put(relativeName, content);
                }
            }
        }

        // Convert application.properties to application.yml if YAML format selected
        if ("yaml".equals(config.getApplicationFormat())) {
            var converted = new TreeMap<String, String>();
            for (var entry2 : allFiles.entrySet()) {
                String key = entry2.getKey();
                if (key.endsWith("application.properties")) {
                    String ymlKey = key.replace("application.properties", "application.yml");
                    converted.put(ymlKey, propertiesToYaml(entry2.getValue()));
                } else {
                    converted.put(key, entry2.getValue());
                }
            }
            allFiles = converted;
        }

        // Build file first, then remaining sorted alphabetically
        var result = new LinkedHashMap<String, String>();
        if (buildFileKey != null) {
            result.put(buildFileKey, buildFileContent);
        }
        result.putAll(allFiles);
        return result;
    }

    ProjectConfig getConfig() { return config; }
    GenerateScreen getGenerateScreen() { return generateScreen; }
    Screen getCurrentScreen() { return currentScreen; }
    void setCurrentScreen(Screen screen) { this.currentScreen = screen; }
    void setMainScreen(MainScreen mainScreen) { this.mainScreen = mainScreen; }
    void setExploreScreen(ExploreScreen exploreScreen) { this.exploreScreen = exploreScreen; }
    CompletableFuture<Void> getActiveGeneration() { return activeGeneration; }

    CompletableFuture<Void> startGeneration() {
        return startGeneration(false);
    }

    CompletableFuture<Void> startGeneration(boolean overwriteConfirmed) {
        if (currentScreen != Screen.GENERATE && currentScreen != Screen.HELP) {
            generationOriginScreen = currentScreen;
        }

        Path outputDir = outputDirSupplier.get().toAbsolutePath().normalize();
        Path projectDir;
        try {
            projectDir = resolveProjectDir(outputDir, config.getArtifactId());
            TargetStatus status = inspectTargetDirectory(projectDir);
            if (status == TargetStatus.NOT_A_DIRECTORY) {
                currentScreen = Screen.GENERATE;
                generateScreen.setError("Target path already exists and is not a directory: " + projectDir);
                activeGeneration = CompletableFuture.completedFuture(null);
                return activeGeneration;
            }
            if (status == TargetStatus.NON_EMPTY_DIRECTORY && !overwriteConfirmed) {
                currentScreen = Screen.GENERATE;
                generateScreen.setConfirmOverwrite(projectDir);
                activeGeneration = CompletableFuture.completedFuture(null);
                return activeGeneration;
            }
        } catch (IOException e) {
            currentScreen = Screen.GENERATE;
            generateScreen.setError("Generation failed: " + e.getMessage());
            activeGeneration = CompletableFuture.completedFuture(null);
            return activeGeneration;
        }

        currentScreen = Screen.GENERATE;
        generateScreen.setGenerating(0.1, "Generating project...");

        activeGeneration = CompletableFuture.runAsync(() -> {
            Path zipPath = null;
            try {
                generateScreen.setGenerating(0.3, "Downloading project...");

                zipPath = client.generateProject(config, outputDir);

                generateScreen.setGenerating(0.6, "Extracting project...");

                extractZip(zipPath, projectDir, overwriteConfirmed);

                generateScreen.setGenerating(0.8, "Detecting IDEs...");

                var ides = ideDetector.get();

                var prefs = configStore.load();
                prefs.setLastProjectType(config.getProjectType());
                prefs.setLastLanguage(config.getLanguage());
                prefs.setLastJavaVersion(config.getJavaVersion());
                prefs.setLastGroupId(config.getGroupId());
                prefs.setLastPackaging(config.getPackaging());
                prefs.setLastApplicationFormat(config.getApplicationFormat());
                configStore.addRecentDependencies(prefs, config.getSelectedDependencies());
                configStore.save(prefs);

                generateScreen.setPostGenerateCommand(prefs.getPostGenerateCommand());
                generateScreen.setSuccess(projectDir, ides);
            } catch (Exception e) {
                generateScreen.setError("Generation failed: " + e.getMessage());
            } finally {
                if (zipPath != null) {
                    try {
                        Files.deleteIfExists(zipPath);
                    } catch (IOException ignored) {
                    }
                }
            }
        });
        return activeGeneration;
    }

    static Path resolveProjectDir(Path outputDir, String artifactId) throws IOException {
        if (artifactId == null || artifactId.isBlank()) {
            throw new IOException("Artifact ID must not be blank");
        }
        Path base = outputDir.toAbsolutePath().normalize();
        Path candidate = base.resolve(artifactId).normalize();
        if (candidate.getParent() == null || !candidate.getParent().equals(base) || candidate.equals(base)) {
            throw new IOException("Invalid artifact ID: " + artifactId);
        }
        return candidate;
    }

    static TargetStatus inspectTargetDirectory(Path targetDir) throws IOException {
        if (!Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            return TargetStatus.READY;
        }
        if (!Files.isDirectory(targetDir)) {
            return TargetStatus.NOT_A_DIRECTORY;
        }
        try (var entries = Files.list(targetDir)) {
            return entries.findAny().isPresent()
                    ? TargetStatus.NON_EMPTY_DIRECTORY
                    : TargetStatus.READY;
        }
    }

    private void launchIde() {
        var ide = generateScreen.getSelectedIde();
        var projectDir = generateScreen.getProjectDir();
        if (ide != null && projectDir != null) {
            try {
                boolean isTerminal = GenerateScreen.TERMINAL_SENTINEL.equals(ide.command());

                if (isTerminal) {
                    pendingTerminalDir = projectDir;
                } else {
                    IdeLauncher.launch(ide, projectDir);
                }

                // Store post-generate hook info before quitting
                var prefs = configStore.load();
                String hookCmd = prefs.getPostGenerateCommand();
                if (hookCmd != null && !hookCmd.isBlank()) {
                    pendingHookCommand = hookCmd;
                    pendingHookDir = projectDir;
                }

                quit();
            } catch (IOException e) {
                generateScreen.setError("Failed to launch IDE: " + e.getMessage());
            }
        }
    }

    void extractZip(Path zipPath, Path destDir, boolean allowOverwrite) throws IOException {
        Path normalizedDestDir = destDir.toAbsolutePath().normalize();
        TargetStatus status = inspectTargetDirectory(normalizedDestDir);
        if (status == TargetStatus.NOT_A_DIRECTORY) {
            throw new IOException("Target path already exists and is not a directory: " + normalizedDestDir);
        }
        if (status == TargetStatus.NON_EMPTY_DIRECTORY && !allowOverwrite) {
            throw new IOException("Target directory already exists and is not empty: " + normalizedDestDir);
        }

        Files.createDirectories(normalizedDestDir);
        try (var zis = new ZipInputStream(Files.newInputStream(zipPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path entryPath = normalizedDestDir.resolve(entry.getName()).normalize();
                if (!entryPath.startsWith(normalizedDestDir)) {
                    throw new IOException("Bad zip entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    if (entryPath.equals(normalizedDestDir)) {
                        throw new IOException("Bad zip entry: " + entry.getName());
                    }
                    Files.createDirectories(entryPath.getParent());
                    if (allowOverwrite) {
                        Files.copy(zis, entryPath, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        Files.copy(zis, entryPath);
                    }
                }
            }
        }
        makeExecutable(normalizedDestDir, "gradlew", "mvnw");

        if ("yaml".equals(config.getApplicationFormat())) {
            convertPropertiesToYaml(normalizedDestDir);
        }
    }

    void makeExecutable(Path destDir, String... scripts) {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }
        for (String script : scripts) {
            Path path = destDir.resolve(script);
            try {
                if (Files.exists(path)) {
                    var perms = new HashSet<>(Files.getPosixFilePermissions(path));
                    perms.add(PosixFilePermission.OWNER_EXECUTE);
                    perms.add(PosixFilePermission.GROUP_EXECUTE);
                    perms.add(PosixFilePermission.OTHERS_EXECUTE);
                    Files.setPosixFilePermissions(path, perms);
                }
            } catch (IOException | UnsupportedOperationException e) {
                System.err.println("WARN: Could not set execute permissions on " + path + ": " + e.getMessage());
            }
        }
    }

    private void convertPropertiesToYaml(Path projectDir) throws IOException {
        try (var stream = Files.walk(projectDir)) {
            var propsFiles = stream
                    .filter(p -> p.getFileName().toString().equals("application.properties"))
                    .toList();
            for (Path propsFile : propsFiles) {
                String content = Files.readString(propsFile);
                String yaml = propertiesToYaml(content);
                Path yamlFile = propsFile.resolveSibling("application.yml");
                Files.writeString(yamlFile, yaml);
                Files.delete(propsFile);
            }
        }
    }

    static String propertiesToYaml(String properties) {
        var lines = properties.lines().toList();
        var sb = new StringBuilder();
        String[] prevParts = new String[0];

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                sb.append(trimmed).append('\n');
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq < 0) {
                sb.append(trimmed).append('\n');
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            String[] parts = key.split("\\.");

            // Find common prefix with previous key
            int common = 0;
            for (int i = 0; i < Math.min(parts.length - 1, prevParts.length - 1); i++) {
                if (parts[i].equals(prevParts[i])) common++;
                else break;
            }

            // Write each new nesting level
            for (int i = common; i < parts.length - 1; i++) {
                sb.append("  ".repeat(i)).append(parts[i]).append(":\n");
            }
            int indent = parts.length - 1;
            sb.append("  ".repeat(indent)).append(parts[parts.length - 1]).append(": ").append(value).append('\n');
            prevParts = parts;
        }
        return sb.toString();
    }

    private Element renderExploreScreen() {
        var t = ThemeManager.current();
        String summary = String.format(
                " Group: %s  Artifact: %s  Boot: %s  Java: %s  Dependencies: %d",
                config.getGroupId(), config.getArtifactId(),
                ProjectConfig.cleanBootVersion(config.getBootVersion()),
                config.getJavaVersion(), config.getSelectedCount()
        );

        return column(
                panel("",
                        row(
                                text("  SPRING INITIALIZR").fg(t.primary()).bold(),
                                spacer(),
                                text("Explore  ").fg(t.secondary())
                        )
                ).rounded().borderColor(t.primary()).length(3),
                row(text(summary).fg(t.textDim())).length(1),
                exploreScreen.render(26),
                row(
                        text("  "),
                        text("\u2190\u2192").fg(t.text()), text(":files  ").fg(t.textDim()),
                        text("\u2191\u2193").fg(t.text()), text(":scroll  ").fg(t.textDim()),
                        text("Enter").fg(t.text()), text(":generate  ").fg(t.textDim()),
                        text("Esc").fg(t.text()), text(":back  ").fg(t.textDim()),
                        spacer()
                ).length(1)
        );
    }

    public static void main(String[] args) throws Exception {
        var app = new SpringInitializrTui();
        app.run();

        // Print project directory for "Open in Terminal" option
        if (app.pendingTerminalDir != null) {
            System.out.println();
            System.out.println("Project generated at: " + app.pendingTerminalDir);
            System.out.println();
            System.out.println("  cd " + app.pendingTerminalDir);
            System.out.println();
        }

        // Execute post-generate hook after the TUI has fully exited.
        if (app.pendingHookCommand != null && app.pendingHookDir != null) {
            boolean isWindows = System.getProperty("os.name").toLowerCase().startsWith("win");

            // On POSIX, replace this process with the hook via exec(). An interactive
            // child such as Claude Code cannot reliably own the terminal while it runs
            // as a child of the still-alive JVM (JLine's native terminal state lingers,
            // the child takes no input and is killed by SIGHUP). exec discards the JVM
            // entirely while keeping the same PID/foreground job/controlling terminal.
            if (!isWindows) {
                try {
                    PosixHook.exec(app.pendingHookDir, app.pendingHookCommand);
                    // Never reached on success.
                } catch (Throwable execFailed) {
                    // Fall back to spawning a child below.
                }
            }

            var pb = isWindows
                    ? new ProcessBuilder("cmd", "/c", app.pendingHookCommand)
                    : new ProcessBuilder("sh", "-c", app.pendingHookCommand);
            pb.directory(app.pendingHookDir.toFile());
            pb.inheritIO();
            Process process = pb.start();
            System.exit(process.waitFor());
        }
    }
}
