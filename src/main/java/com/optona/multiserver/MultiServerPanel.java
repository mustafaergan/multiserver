package com.optona.multiserver;

import com.intellij.execution.ProgramRunnerUtil;
import com.intellij.execution.RunManager;
import com.intellij.execution.RunnerAndConfigurationSettings;
import com.intellij.execution.executors.DefaultDebugExecutor;
import com.intellij.execution.remote.RemoteConfiguration;
import com.intellij.execution.remote.RemoteConfigurationType;
import com.intellij.icons.AllIcons;
import com.intellij.ide.ActivityTracker;
import com.intellij.ide.BrowserUtil;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.SimpleToolWindowPanel;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.ui.ColoredTableCellRenderer;
import com.intellij.ui.ScrollPaneFactory;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.table.JBTable;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import com.optona.multiserver.core.Home;
import com.optona.multiserver.core.Json;
import com.optona.multiserver.core.ToolException;
import org.jetbrains.annotations.NotNull;

import javax.swing.Icon;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** The tool window: one row per server instance, refreshed from the daemon every two seconds while visible. */
final class MultiServerPanel extends SimpleToolWindowPanel implements Disposable {
    private static final String[] COLUMNS = {"Server", "Branch", "State", "URL", "Debug Port", "Note"};

    private final Project project;
    private final ToolWindow toolWindow;
    private final RowsModel model = new RowsModel();
    private final JBTable table = new JBTable(model);
    private final JBLabel footer = new JBLabel();
    private final ScheduledFuture<?> poll;
    private volatile String configFile;

    MultiServerPanel(Project project, ToolWindow toolWindow) {
        super(false, true);
        this.project = project;
        this.toolWindow = toolWindow;

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setShowGrid(false);
        table.setDefaultRenderer(Object.class, new CellRenderer());
        table.getEmptyText().setText("No servers yet");
        table.getEmptyText().appendSecondaryText("Edit servers.json", SimpleTextAttributes.LINK_ATTRIBUTES, e -> editConfiguration());
        int[] widths = {160, 150, 90, 260, 90, 400};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(JBUI.scale(widths[i]));
        for (int i : new int[] {0, 2, 4}) table.getColumnModel().getColumn(i).setMinWidth(JBUI.scale(70));

        footer.setBorder(JBUI.Borders.empty(3, 8));
        footer.setVisible(false);
        javax.swing.JPanel center = new javax.swing.JPanel(new BorderLayout());
        center.add(ScrollPaneFactory.createScrollPane(table, true), BorderLayout.CENTER);
        center.add(footer, BorderLayout.SOUTH);
        setContent(center);

        ActionToolbar toolbar = ActionManager.getInstance().createActionToolbar("MultiServerToolbar", actions(), false);
        toolbar.setTargetComponent(this);
        setToolbar(toolbar.getComponent());
        // Re-evaluate the buttons at once; otherwise the first click after selecting a row can hit a disabled button.
        table.getSelectionModel().addListSelectionListener(e -> ActivityTracker.getInstance().inc());

        poll = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(this::refreshIfVisible, 0, 2, TimeUnit.SECONDS);
    }

    @Override
    public void dispose() {
        poll.cancel(false);
    }

    // ---- data ---------------------------------------------------------------------------------------------------

    private void refreshIfVisible() {
        if (project.isDisposed() || !toolWindow.isVisible()) return;
        refresh();
    }

    @SuppressWarnings("unchecked")
    private void refresh() {
        List<Map<String, Object>> rows = new ArrayList<>();
        String message;
        try {
            Map<String, Object> status = MultiServerService.getInstance().call("status", new LinkedHashMap<>());
            for (Object o : Json.list(status, "servers")) rows.add((Map<String, Object>) o);
            configFile = Json.str(status, "configFile");
            message = Json.str(status, "configError");
        } catch (Exception e) {
            message = "Multi Server is not reachable: " + e.getMessage();
        }
        String text = message;
        ApplicationManager.getApplication().invokeLater(() -> {
            Map<String, Object> selected = selected();
            model.setRows(rows);
            if (selected != null) {
                for (int i = 0; i < rows.size(); i++) {
                    if (selected.get("id").equals(rows.get(i).get("id"))) table.getSelectionModel().setSelectionInterval(i, i);
                }
            }
            footer.setText(text);
            footer.setIcon(text == null ? null : AllIcons.General.Warning);
            footer.setVisible(text != null);
        }, ModalityState.any(), project.getDisposed());
    }

    private Map<String, Object> selected() {
        int row = table.getSelectedRow();
        return row < 0 || row >= model.rows.size() ? null : model.rows.get(row);
    }

    /** Arguments naming the selected row: the server, plus the branch when it runs from a worktree. */
    private static Map<String, Object> target(Map<String, Object> row) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("server", row.get("server"));
        if (Boolean.TRUE.equals(row.get("worktree"))) a.put("branch", row.get("branch"));
        a.put("waitSeconds", 0);
        return a;
    }

    private void run(String tool, Map<String, Object> arguments) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                MultiServerService.getInstance().call(tool, arguments);
            } catch (ToolException e) {
                notify(e.getMessage(), NotificationType.WARNING);
            } catch (Exception e) {
                notify("Multi Server: " + e.getMessage(), NotificationType.ERROR);
            }
            refresh();
        });
    }

    private void notify(String text, NotificationType type) {
        NotificationGroupManager.getInstance().getNotificationGroup("MyDebug Multi Server")
            .createNotification(text == null ? "Unknown error" : text, type).notify(project);
    }

    // ---- actions ------------------------------------------------------------------------------------------------

    private DefaultActionGroup actions() {
        DefaultActionGroup g = new DefaultActionGroup();
        g.add(new RowAction("Start", "Build and start the selected server", AllIcons.Actions.Execute,
            r -> !active(r), r -> run("start_server", target(r))));
        g.add(new RowAction("Start a Branch...", "Run another branch of the selected server next to it, from a git worktree",
            AllIcons.Vcs.Branch, r -> true, this::startBranch));
        g.add(new RowAction("Restart", "Stop, rebuild and start the selected server", AllIcons.Actions.Restart,
            MultiServerPanel::active, r -> run("restart_server", target(r))));
        g.add(new RowAction("Stop", "Stop the selected server", AllIcons.Actions.Suspend,
            MultiServerPanel::active, r -> run("stop_server", target(r))));
        g.addSeparator();
        g.add(new PlainAction("Start All", "Start every configured server in dependency order", AllIcons.Actions.RunAll,
            () -> run("start_all", Json.obj("waitSeconds", 0))));
        g.add(new PlainAction("Stop All", "Stop every running server", AllIcons.Run.Stop,
            () -> run("stop_all", new LinkedHashMap<>())));
        g.addSeparator();
        g.add(new RowAction("Open in Browser", "Open the server's URL", AllIcons.General.Web,
            r -> r.get("url") != null, r -> BrowserUtil.browse(String.valueOf(r.get("url")))));
        g.add(new RowAction("Show Log", "Open the console log, or the build log when the build failed", AllIcons.Debugger.Console,
            r -> r.get("consoleLog") != null, this::showLog));
        g.add(new RowAction("Attach Debugger", "Attach the debugger to the selected server", AllIcons.Actions.StartDebugger,
            r -> r.get("debugPort") != null, this::attachDebugger));
        g.addSeparator();
        g.add(new PlainAction("Edit servers.json", "Open the list of servers, Tomcats and profiles", AllIcons.General.Settings,
            this::editConfiguration));
        g.add(new PlainAction("Connect an AI Agent", "Show how to add Multi Server to Claude Code, Cursor and other MCP clients",
            AllIcons.Nodes.Plugin, () -> new ConnectAgentDialog(project).show()));
        g.add(new PlainAction("Clean Up", "Delete the folders and git worktrees of stopped servers", AllIcons.Actions.GC,
            () -> run("clean", new LinkedHashMap<>())));
        return g;
    }

    private static boolean active(Map<String, Object> row) {
        String s = String.valueOf(row.get("state"));
        return s.equals("building") || s.equals("starting") || s.equals("running");
    }

    private void startBranch(Map<String, Object> row) {
        String branch = Messages.showInputDialog(project,
            "Branch of " + row.get("server") + " to run next to the others:", "Start a Branch", null);
        if (branch == null || branch.trim().isEmpty()) return;
        run("start_server", Json.obj("server", row.get("server"), "branch", branch.trim(), "waitSeconds", 0));
    }

    private void showLog(Map<String, Object> row) {
        Path console = Paths.get(String.valueOf(row.get("consoleLog")));
        Object build = row.get("buildLog");
        boolean buildFailed = String.valueOf(row.get("error")).startsWith("Build");
        openFile(build != null && (buildFailed || !Files.isRegularFile(console)) ? Paths.get(String.valueOf(build)) : console);
    }

    private void editConfiguration() {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                Path file = configFile != null ? Paths.get(configFile) : Home.dir().resolve(Home.CONFIG);
                if (!Files.isRegularFile(file)) {
                    Files.createDirectories(file.getParent());
                    Files.write(file, Home.configTemplate().getBytes(StandardCharsets.UTF_8));
                }
                openFile(file);
            } catch (Exception e) {
                notify("Cannot open servers.json: " + e.getMessage(), NotificationType.ERROR);
            }
        });
    }

    private void openFile(Path file) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file);
            if (vf == null) {
                notify("Not found: " + file, NotificationType.WARNING);
                return;
            }
            vf.refresh(false, false);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!project.isDisposed()) FileEditorManager.getInstance(project).openFile(vf, true);
            });
        });
    }

    private void attachDebugger(Map<String, Object> row) {
        RunnerAndConfigurationSettings settings = RunManager.getInstance(project)
            .createConfiguration("Multi Server: " + row.get("id"), RemoteConfigurationType.class);
        RemoteConfiguration remote = (RemoteConfiguration) settings.getConfiguration();
        remote.HOST = "127.0.0.1";
        remote.PORT = String.valueOf(row.get("debugPort"));
        remote.USE_SOCKET_TRANSPORT = true;
        remote.SERVER_MODE = false;
        settings.setTemporary(true);
        ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance());
    }

    private final class RowAction extends DumbAwareAction {
        private final Predicate<Map<String, Object>> enabled;
        private final java.util.function.Consumer<Map<String, Object>> action;

        RowAction(String text, String description, Icon icon, Predicate<Map<String, Object>> enabled,
                  java.util.function.Consumer<Map<String, Object>> action) {
            super(text, description, icon);
            this.enabled = enabled;
            this.action = action;
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            Map<String, Object> row = selected();
            e.getPresentation().setEnabled(row != null && enabled.test(row));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Map<String, Object> row = selected();
            if (row != null) action.accept(row);
        }
    }

    private static final class PlainAction extends DumbAwareAction {
        private final Runnable action;

        PlainAction(String text, String description, Icon icon, Runnable action) {
            super(text, description, icon);
            this.action = action;
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.BGT;
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            action.run();
        }
    }

    // ---- table --------------------------------------------------------------------------------------------------

    private static final class RowsModel extends AbstractTableModel {
        private List<Map<String, Object>> rows = new ArrayList<>();

        void setRows(List<Map<String, Object>> rows) {
            this.rows = rows;
            fireTableDataChanged();
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            Map<String, Object> r = rows.get(rowIndex);
            switch (columnIndex) {
                case 0: return r.get("server");
                case 1: return r.get("branch") == null ? "" : r.get("branch") + (Boolean.TRUE.equals(r.get("worktree")) ? "  (worktree)" : "");
                case 2: return r.get("state");
                case 3: return r.get("url") == null ? "" : r.get("url");
                case 4: return r.get("debugPort") == null ? "" : r.get("debugPort");
                default: return note(r);
            }
        }

        private static String note(Map<String, Object> r) {
            Object error = r.get("error");
            if (error != null) return String.valueOf(error).split("\r?\n", 2)[0];
            if (Boolean.TRUE.equals(r.get("stale"))) return String.valueOf(r.get("staleReason"));
            return "";
        }
    }

    private final class CellRenderer extends ColoredTableCellRenderer {
        @Override
        protected void customizeCellRenderer(@NotNull JTable t, Object value, boolean selected, boolean hasFocus, int row, int column) {
            setBorder(JBUI.Borders.empty(0, 6));
            Map<String, Object> r = row < model.rows.size() ? model.rows.get(row) : null;
            String state = r == null ? "" : String.valueOf(r.get("state"));
            SimpleTextAttributes attributes = SimpleTextAttributes.REGULAR_ATTRIBUTES;
            if (column == 2) {
                if (state.equals("running")) {
                    setIcon(Boolean.TRUE.equals(r.get("stale")) ? AllIcons.General.Warning : AllIcons.RunConfigurations.TestPassed);
                } else if (state.equals("failed")) {
                    setIcon(AllIcons.General.Error);
                    attributes = SimpleTextAttributes.ERROR_ATTRIBUTES;
                } else if (state.equals("stopped")) {
                    attributes = SimpleTextAttributes.GRAYED_ATTRIBUTES;
                } else {
                    setIcon(AllIcons.Process.Step_1);
                }
            } else if (column == 5 && state.equals("failed")) {
                attributes = SimpleTextAttributes.ERROR_ATTRIBUTES;
            }
            append(value == null ? "" : String.valueOf(value), attributes);
            if (column == 5 && r != null && r.get("error") != null) setToolTipText(String.valueOf(r.get("error")));
            else setToolTipText(null);
        }
    }
}
