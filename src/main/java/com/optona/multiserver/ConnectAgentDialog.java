package com.optona.multiserver;

import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.ScrollPaneFactory;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.JBUI;
import com.optona.multiserver.core.Home;
import org.jetbrains.annotations.NotNull;

import javax.swing.Action;
import javax.swing.JComponent;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;

/** Shows the command and the JSON that register Multi Server with an MCP client. */
final class ConnectAgentDialog extends DialogWrapper {
    private final String claudeCommand;
    private final String json;

    ConnectAgentDialog(Project project) {
        super(project);
        String launcher = MultiServerService.launcher().toString();
        try {
            MultiServerService.getInstance().install();
        } catch (Exception ignored) {
            // The launcher is written again on the first connection; the text below is still correct.
        }
        // A .cmd file cannot be started directly by most MCP clients on Windows, hence cmd /c.
        claudeCommand = Home.windows()
            ? "claude mcp add multiserver -- cmd /c \"" + launcher + "\" mcp"
            : "claude mcp add multiserver -- \"" + launcher + "\" mcp";
        String command = Home.windows() ? "\"command\": \"cmd\", \"args\": [\"/c\", \"" + launcher.replace("\\", "\\\\") + "\", \"mcp\"]"
            : "\"command\": \"" + launcher + "\", \"args\": [\"mcp\"]";
        json = "{\n  \"mcpServers\": {\n    \"multiserver\": { " + command + " }\n  }\n}";
        setTitle("Connect an AI Agent");
        setOKButtonText("Close");
        init();
    }

    @Override
    protected JComponent createCenterPanel() {
        JBTextArea area = new JBTextArea(
            "Multi Server is an MCP server that runs on this machine. Once registered, an agent can list your\n"
            + "servers, start a repository or one of its branches, restart it after a change and read its log.\n"
            + "It can run only what servers.json defines.\n\n"
            + "Claude Code - run once in a terminal:\n\n  " + claudeCommand + "\n\n"
            + "Cursor, Claude Desktop, Codex and other MCP clients - add a stdio server:\n\n" + json + "\n");
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
        area.setBorder(JBUI.Borders.empty(8));
        JComponent scroll = ScrollPaneFactory.createScrollPane(area);
        scroll.setPreferredSize(new Dimension(JBUI.scale(760), JBUI.scale(330)));
        return scroll;
    }

    @Override
    protected Action @NotNull [] createActions() {
        return new Action[] {
            new CopyAction("Copy Claude Code Command", claudeCommand),
            new CopyAction("Copy JSON", json),
            getOKAction(),
        };
    }

    private static final class CopyAction extends javax.swing.AbstractAction {
        private final String text;

        CopyAction(String name, String text) {
            super(name);
            this.text = text;
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            CopyPasteManager.getInstance().setContents(new StringSelection(text));
        }
    }
}
