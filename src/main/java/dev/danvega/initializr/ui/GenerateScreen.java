package dev.danvega.initializr.ui;

import dev.danvega.initializr.util.IdeLauncher;
import dev.tamboui.toolkit.element.Element;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static dev.tamboui.toolkit.Toolkit.*;

/**
 * Post-generation screen showing project info, directory tree, and IDE selection.
 */
public class GenerateScreen {

    public enum State { GENERATING, CONFIRM_OVERWRITE, SUCCESS, ERROR }

    private volatile State state = State.GENERATING;
    private volatile double progress = 0.0;
    private volatile String statusMessage = "Generating project...";
    private volatile Path projectDir;
    private volatile List<IdeLauncher.DetectedIde> detectedIdes = List.of();
    private int selectedIdeIndex = 0;
    private volatile String errorMessage;
    private volatile String postGenerateCommand = "";

    public void setGenerating(double progress, String message) {
        this.progress = progress;
        this.statusMessage = message;
        this.state = State.GENERATING;
    }

    public void setConfirmOverwrite(Path projectDir) {
        this.projectDir = projectDir;
        this.state = State.CONFIRM_OVERWRITE;
    }

    public static final String TERMINAL_SENTINEL = "__terminal__";

    public void setSuccess(Path projectDir, List<IdeLauncher.DetectedIde> ides) {
        this.projectDir = projectDir;
        var list = new ArrayList<>(ides);
        list.add(new IdeLauncher.DetectedIde("Open in Terminal", TERMINAL_SENTINEL, null));
        this.detectedIdes = list;
        this.selectedIdeIndex = 0;
        this.progress = 1.0;
        this.state = State.SUCCESS;
    }

    public void setError(String message) {
        this.errorMessage = message;
        this.state = State.ERROR;
    }

    public State getState() { return state; }

    public void moveIdeUp() {
        if (selectedIdeIndex > 0) selectedIdeIndex--;
    }

    public void moveIdeDown() {
        if (selectedIdeIndex < detectedIdes.size() - 1) selectedIdeIndex++;
    }

    public IdeLauncher.DetectedIde getSelectedIde() {
        if (detectedIdes.isEmpty()) return null;
        return detectedIdes.get(selectedIdeIndex);
    }

    public Path getProjectDir() { return projectDir; }

    public void setPostGenerateCommand(String command) {
        this.postGenerateCommand = command != null ? command : "";
    }

    public Element render() {
        return switch (state) {
            case GENERATING -> renderGenerating();
            case CONFIRM_OVERWRITE -> renderConfirmOverwrite();
            case SUCCESS -> renderSuccess();
            case ERROR -> renderError();
        };
    }

    private Element renderGenerating() {
        var t = ThemeManager.current();
        return panel("Generating Project",
                column(
                        spacer(),
                        text("  " + statusMessage).fg(t.text()),
                        gauge(progress).fg(t.primary()),
                        spacer()
                )
        ).rounded().borderColor(t.primary()).id("generate-panel");
    }

    private Element renderSuccess() {
        var t = ThemeManager.current();
        var elements = new ArrayList<Element>();

        elements.add(text("  \u2713 Project Generated!").fg(t.success()).bold());
        elements.add(text(""));
        elements.add(text("  Extracted to: " + projectDir).fg(t.text()));
        elements.add(text(""));

        // IDE selection
        if (!detectedIdes.isEmpty()) {
            elements.add(text("  Open with:").fg(t.text()).bold());
            for (int i = 0; i < detectedIdes.size(); i++) {
                var ide = detectedIdes.get(i);
                String prefix = i == selectedIdeIndex ? "    \u25b8 " : "      ";
                var line = text(prefix + ide.name());
                if (i == selectedIdeIndex) {
                    line = line.fg(t.primary()).bold();
                } else {
                    line = line.fg(t.text());
                }
                elements.add(line);
            }
        } else {
            elements.add(text("  No IDEs detected. Open the project manually:").fg(t.accent()));
            elements.add(text("  " + projectDir).fg(t.text()));
        }

        elements.add(text(""));
        var selectedIde = getSelectedIde();
        boolean isTerminal = selectedIde != null && TERMINAL_SENTINEL.equals(selectedIde.command());
        String openTarget = isTerminal ? "Open in Terminal" : "Open" + (selectedIde != null ? " in " + selectedIde.name() : "");
        String openLabel = postGenerateCommand.isBlank()
                ? "  [Enter] " + openTarget + "  "
                : "  [Enter] " + openTarget + " + run " + postGenerateCommand + "  ";
        elements.add(
                row(
                        text(openLabel).fg(t.primary()),
                        text("  [g] Generate Another  ").fg(t.text()),
                        text("  [q] Quit  ").fg(t.textDim())
                )
        );

        return panel("\u2713 Project Generated!",
                column(elements.toArray(Element[]::new))
        ).rounded().borderColor(t.success()).id("success-panel");
    }

    private Element renderConfirmOverwrite() {
        var t = ThemeManager.current();
        return panel("Directory Already Exists",
                column(
                        text("  Target directory is not empty: " + projectDir).fg(t.accent()).bold(),
                        text(""),
                        text("  Generating here will overwrite existing project files.").fg(t.text()),
                        text(""),
                        row(
                                text("  [y] Overwrite  ").fg(t.error()).bold(),
                                text("  [n / Esc] Cancel  ").fg(t.text()),
                                text("  [q] Quit  ").fg(t.textDim())
                        )
                )
        ).rounded().borderColor(t.accent()).id("confirm-overwrite-panel");
    }

    private Element renderError() {
        var t = ThemeManager.current();
        return panel("Error",
                column(
                        text("  " + errorMessage).fg(t.error()),
                        text(""),
                        text("  Press [r] to retry, [Esc] to go back, or [q] to quit").fg(t.textDim())
                )
        ).rounded().borderColor(t.error()).id("error-panel");
    }
}
