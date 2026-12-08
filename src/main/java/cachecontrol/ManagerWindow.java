package cachecontrol;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableRowSorter;

/** The manager window: browse tracked files of all programs, filter them and delete them. */
final class ManagerWindow extends JFrame {
    private static final String ALL_PROGRAMS = "All programs", ALL_TYPES = "All types";
    private static final String[] SOURCES = {"All sources", "Recorded", "Discovered", "Unconfirmed"};
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static ManagerWindow instance;

    private final Index index = Index.get();
    private final FileTableModel model = new FileTableModel();
    private final JTable table = new JTable(model) {
        @Override
        public Component prepareRenderer(TableCellRenderer r, int row, int col) {
            Component c = super.prepareRenderer(r, row, col);
            if (!isRowSelected(row)) {
                Entry e = model.row(convertRowIndexToModel(row));
                c.setForeground(e.gone ? Color.GRAY : getForeground());
            }
            return c;
        }
    };
    private final JComboBox<String> programBox = new JComboBox<>();
    private final JComboBox<Object> typeBox = new JComboBox<>();
    private final JComboBox<String> sourceBox = new JComboBox<>(SOURCES);
    private final JTextField search = new JTextField(18);
    private final JCheckBox showGone = new JCheckBox("Show gone");
    private final JLabel summary = new JLabel(" ");
    private final JLabel status = new JLabel(" ");
    private final List<JComponent> actions = new ArrayList<>();
    private final Map<String, Long> programSizes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Runnable indexListener = () -> SwingUtilities.invokeLater(this::reload);
    private final Timer poll;
    private List<Entry> all = List.of();
    private boolean updatingCombo;

    /** Opens the window or brings it to the front. */
    static void open(boolean standalone) {
        SwingUtilities.invokeLater(() -> {
            if (instance == null) {
                if (standalone) {
                    try {
                        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
                    } catch (Exception ignored) {
                        // default look and feel
                    }
                }
                instance = new ManagerWindow(standalone);
            }
            instance.setVisible(true);
            instance.setExtendedState(instance.getExtendedState() & ~ICONIFIED);
            instance.toFront();
        });
    }

    private ManagerWindow(boolean standalone) {
        super("CacheControl");
        setDefaultCloseOperation(standalone ? EXIT_ON_CLOSE : DISPOSE_ON_CLOSE);
        setSize(1200, 700);
        setLocationByPlatform(true);

        // ---- filters
        typeBox.addItem(ALL_TYPES);
        for (FileKind t : FileKind.values()) typeBox.addItem(t);
        programBox.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int i, boolean sel, boolean focus) {
                Long size = programSizes.get(String.valueOf(value));
                String text = size == null ? String.valueOf(value) : value + "  (" + PathUtil.humanSize(size) + ")";
                return super.getListCellRendererComponent(list, text, i, sel, focus);
            }
        });
        programBox.addActionListener(e -> {
            if (!updatingCombo) applyFilter();
        });
        typeBox.addActionListener(e -> applyFilter());
        sourceBox.addActionListener(e -> applyFilter());
        showGone.addActionListener(e -> applyFilter());
        search.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { applyFilter(); }
            public void removeUpdate(DocumentEvent e) { applyFilter(); }
            public void changedUpdate(DocumentEvent e) { applyFilter(); }
        });
        JPanel filters = new JPanel(new FlowLayout(FlowLayout.LEFT));
        filters.add(programBox);
        filters.add(typeBox);
        filters.add(sourceBox);
        filters.add(new JLabel("Search:"));
        filters.add(search);
        filters.add(showGone);

        // ---- table
        table.setAutoCreateRowSorter(false);
        table.setRowSorter(new TableRowSorter<>(model));
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setFillsViewportHeight(true);
        DefaultTableCellRenderer sizeRenderer = new DefaultTableCellRenderer() {
            @Override
            protected void setValue(Object v) {
                setText(v instanceof Long l ? PathUtil.humanSize(l) : "");
            }
        };
        sizeRenderer.setHorizontalAlignment(SwingConstants.RIGHT);
        DefaultTableCellRenderer dateRenderer = new DefaultTableCellRenderer() {
            @Override
            protected void setValue(Object v) {
                setText(v instanceof Long l && l > 0 ? DATE.format(Instant.ofEpochMilli(l)) : "");
            }
        };
        table.getColumnModel().getColumn(FileTableModel.SIZE).setCellRenderer(sizeRenderer);
        table.getColumnModel().getColumn(FileTableModel.LAST_WRITE).setCellRenderer(dateRenderer);
        int[] widths = {560, 130, 100, 80, 120, 170};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    List<Entry> sel = selected();
                    if (!sel.isEmpty()) openFolder(sel.get(0));
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                popup(e);
            }
        });

        // ---- buttons
        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT));
        row1.add(button("Discover...", this::discover));
        row1.add(button("Refresh", this::refresh));
        row1.add(button("Confirm selected", () -> confirm(selected())));
        row1.add(button("Confirm all shown", () -> confirm(model.rows())));
        row1.add(button("Change type...", this::changeType));
        row1.add(button("Edit rules...", this::editRules));
        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT));
        row2.add(button("Delete selected", () -> delete(selected(), null, "Delete selected")));
        row2.add(button("Delete all of type...", this::deleteType));
        row2.add(button("Delete everything for program...", this::deleteProgram));
        row2.add(button("Delete older than...", this::deleteOlder));
        row2.add(button("Clean up gone", this::cleanGone));
        JPanel buttons = new JPanel(new GridLayout(2, 1));
        buttons.add(row1);
        buttons.add(row2);

        JPanel bottom = new JPanel(new BorderLayout());
        summary.setBorder(BorderFactory.createEmptyBorder(4, 8, 0, 8));
        status.setBorder(BorderFactory.createEmptyBorder(0, 8, 4, 8));
        status.setForeground(Color.GRAY);
        bottom.add(summary, BorderLayout.NORTH);
        bottom.add(buttons, BorderLayout.CENTER);
        bottom.add(status, BorderLayout.SOUTH);

        add(filters, BorderLayout.NORTH);
        add(new JScrollPane(table), BorderLayout.CENTER);
        add(bottom, BorderLayout.SOUTH);

        // ---- keep in sync with other processes
        index.addListener(indexListener);
        poll = new Timer(10_000, e -> runQuietly(index::syncIfNeeded));
        poll.start();
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent e) {
                poll.stop();
                index.removeListener(indexListener);
                instance = null;
            }
        });

        reload();
        background("Loading...", () -> {
            index.sync();
            return null;
        }, r -> measure());
    }

    /** Sizes are fetched lazily: folders (and anything recorded without a size) are measured when shown. */
    private void measure() {
        background("Measuring folders...", () -> {
            measureSizes(index);
            index.sync();
            return null;
        }, r -> reload());
    }

    static void measureSizes(Index index) {
        for (Entry e : index.entries()) {
            if (e.gone || !(e.dir || e.size < 0)) continue;
            Path p = Path.of(e.path);
            if (!Files.exists(p)) continue;
            long[] sm = PathUtil.sizeAndMtime(p);
            index.updateSize(e.key(), sm[0], sm[1]);
        }
    }

    private JButton button(String text, Runnable action) {
        JButton b = new JButton(text);
        b.addActionListener(e -> action.run());
        actions.add(b);
        return b;
    }

    private void popup(MouseEvent e) {
        if (!e.isPopupTrigger()) return;
        int row = table.rowAtPoint(e.getPoint());
        if (row >= 0 && !table.isRowSelected(row)) table.setRowSelectionInterval(row, row);
        List<Entry> sel = selected();
        if (sel.isEmpty()) return;
        JPopupMenu m = new JPopupMenu();
        m.add(item("Open folder", () -> openFolder(sel.get(0))));
        m.add(item("Delete...", () -> delete(sel, null, "Delete selected")));
        m.add(item("Confirm", () -> confirm(sel)));
        m.add(item("Change type...", this::changeType));
        m.show(table, e.getX(), e.getY());
    }

    private static JMenuItem item(String text, Runnable action) {
        JMenuItem i = new JMenuItem(text);
        i.addActionListener(e -> action.run());
        return i;
    }

    // ------------------------------------------------------------ data

    /** Re-reads the index (in memory) and rebuilds the combo and table, keeping the selection. */
    private void reload() {
        Set<String> keep = new HashSet<>();
        for (Entry e : selected()) keep.add(e.key());
        all = index.entries();

        programSizes.clear();
        for (Index.Program p : index.programs()) programSizes.put(p.name, 0L);
        Set<String> nested = Index.nested(all);
        for (Entry e : all)
            if (!e.gone && !nested.contains(e.key()))
                for (String p : e.programs) programSizes.merge(p, Math.max(0, e.size), Long::sum);
        Object current = programBox.getSelectedItem();
        updatingCombo = true;
        programBox.removeAllItems();
        programBox.addItem(ALL_PROGRAMS);
        for (String p : programSizes.keySet()) programBox.addItem(p);
        programBox.setSelectedItem(current != null && (current.equals(ALL_PROGRAMS) || programSizes.containsKey((String) current))
                ? current : ALL_PROGRAMS);
        updatingCombo = false;

        applyFilter();
        for (int i = 0; i < table.getRowCount(); i++)
            if (keep.contains(model.row(table.convertRowIndexToModel(i)).key())) table.addRowSelectionInterval(i, i);
    }

    private String selectedProgram() {
        Object p = programBox.getSelectedItem();
        return p == null || p.equals(ALL_PROGRAMS) ? null : (String) p;
    }

    private FileKind selectedType() {
        return typeBox.getSelectedItem() instanceof FileKind t ? t : null;
    }

    /** Everything the dropdowns and search select (gone entries only when shown). */
    private Predicate<Entry> filter() {
        String program = selectedProgram();
        FileKind type = selectedType();
        int source = sourceBox.getSelectedIndex();
        String q = search.getText().strip().toLowerCase(Locale.ROOT);
        boolean gone = showGone.isSelected();
        return e -> (program == null || e.programs.contains(program))
                && (type == null || e.type == type)
                && (source <= 0
                    || (source == 1 && e.source == Entry.Source.RECORDED)
                    || (source == 2 && e.source == Entry.Source.DISCOVERED)
                    || (source == 3 && !e.bulkDeletable()))
                && (q.isEmpty() || e.path.toLowerCase(Locale.ROOT).contains(q))
                && (gone || !e.gone);
    }

    private void applyFilter() {
        List<Entry> rows = all.stream().filter(filter()).toList();
        model.setRows(rows);
        long total = 0;
        Map<FileKind, Long> byType = new EnumMap<>(FileKind.class);
        Set<String> nested = Index.nested(rows); // a folder already counts the items inside it
        for (Entry e : rows) {
            if (e.gone || nested.contains(e.key())) continue;
            total += Math.max(0, e.size);
            byType.merge(e.type, Math.max(0, e.size), Long::sum);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(rows.size()).append(rows.size() == 1 ? " item, " : " items, ").append(PathUtil.humanSize(total));
        if (!byType.isEmpty()) {
            sb.append("     ");
            byType.forEach((t, s) -> sb.append(t).append(' ').append(PathUtil.humanSize(s)).append("   "));
        }
        summary.setText(sb.toString());
    }

    private List<Entry> selected() {
        List<Entry> l = new ArrayList<>();
        for (int r : table.getSelectedRows()) l.add(model.row(table.convertRowIndexToModel(r)));
        return l;
    }

    private static List<String> keys(Collection<Entry> entries) {
        return entries.stream().map(Entry::key).toList();
    }

    // ------------------------------------------------------------ background work

    private <T> void background(String what, Callable<T> work, Consumer<T> done) {
        setBusy(what);
        new SwingWorker<T, Void>() {
            @Override
            protected T doInBackground() throws Exception {
                return work.call();
            }

            @Override
            protected void done() {
                setBusy(null);
                try {
                    done.accept(get());
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    JOptionPane.showMessageDialog(ManagerWindow.this, c.getMessage(), "CacheControl",
                            JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void setBusy(String what) {
        status.setText(what == null ? " " : what);
        for (JComponent c : actions) c.setEnabled(what == null);
    }

    private interface IORunnable {
        void run() throws IOException;
    }

    private static void runQuietly(IORunnable r) {
        Thread t = new Thread(() -> {
            try {
                r.run();
            } catch (IOException | RuntimeException ignored) {
                // next poll tries again
            }
        }, "cachecontrol-poll");
        t.setDaemon(true);
        t.start();
    }

    private void syncThenReload(String what) {
        background(what, () -> {
            index.sync();
            return null;
        }, r -> reload());
    }

    // ------------------------------------------------------------ actions

    private void discover() {
        String last = index.setting("discoverRoot");
        JFileChooser fc = new JFileChooser(last != null ? last : System.getProperty("user.dir"));
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("Folder with your projects (each subfolder is a program)");
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path root = fc.getSelectedFile().toPath();
        index.setSetting("discoverRoot", PathUtil.norm(root));
        background("Discovering...", () -> {
            int n = Discover.run(root, index, name -> SwingUtilities.invokeLater(() -> status.setText("Discovering " + name + "...")));
            index.sync();
            return n;
        }, n -> {
            reload();
            JOptionPane.showMessageDialog(this, "Found " + n + " items.\n\nNew ones are marked \"discovered (unconfirmed)\": "
                    + "check them and use Confirm before deleting them in bulk.\nSingle items can always be deleted with Delete selected.",
                    "Discover", JOptionPane.INFORMATION_MESSAGE);
        });
    }

    private void refresh() {
        background("Checking files...", () -> {
            for (Entry e : index.entries()) index.setGone(e.key(), !Files.exists(Path.of(e.path)));
            measureSizes(index);
            index.sync();
            return null;
        }, r -> reload());
    }

    private void confirm(List<Entry> entries) {
        List<Entry> todo = entries.stream().filter(e -> !e.bulkDeletable()).toList();
        if (todo.isEmpty()) return;
        index.confirm(keys(todo));
        syncThenReload("Saving...");
    }

    private void changeType() {
        List<Entry> sel = selected();
        if (sel.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Select one or more rows first.");
            return;
        }
        JComboBox<FileKind> box = new JComboBox<>(FileKind.values());
        box.setSelectedItem(sel.get(0).type);
        if (JOptionPane.showConfirmDialog(this, box, "FileKind for " + sel.size() + " item(s)", JOptionPane.OK_CANCEL_OPTION)
                != JOptionPane.OK_OPTION) return;
        index.setType(keys(sel), (FileKind) box.getSelectedItem());
        syncThenReload("Saving...");
    }

    private void editRules() {
        String program = selectedProgram();
        if (program == null) {
            JOptionPane.showMessageDialog(this, "Pick a program in the dropdown first.");
            return;
        }
        Index.Program p = index.program(program);
        if (p == null || p.root == null) {
            JOptionPane.showMessageDialog(this, "The folder of " + program + " isn't known yet.");
            return;
        }
        Path f = Path.of(p.root, Rules.FILE_NAME);
        try {
            if (!Files.exists(f)) Files.writeString(f, rulesTemplate(program), StandardCharsets.UTF_8);
            Desktop d = Desktop.getDesktop();
            if (d.isSupported(Desktop.Action.EDIT)) d.edit(f.toFile());
            else d.open(f.toFile());
        } catch (IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this, "Couldn't open " + f + ":\n" + e.getMessage());
        }
    }

    private static String rulesTemplate(String program) {
        return """
                # CacheControl rules for %s
                #
                # include <glob> [TYPE]   track these files too (relative to this folder; %%APPDATA%%, %%LOCALAPPDATA%% and ~ work)
                # exclude <glob>          never track or discover these
                # ** matches across folders, * and ? within one.
                # Types: CACHE CONFIG DEPENDENCY LOG TEMP USER_DATA CRASH_DUMP BUILD_OUTPUT OTHER
                #
                # include  downloads/**  USER_DATA
                # exclude  presets/**
                """.formatted(program);
    }

    private void openFolder(Entry e) {
        Path p = Path.of(e.path);
        try {
            if (PathUtil.WINDOWS && Files.exists(p))
                new ProcessBuilder("explorer.exe", "/select," + p.toString().replace('/', '\\')).start();
            else {
                Path dir = Files.isDirectory(p) ? p : p.getParent();
                if (dir != null && Files.isDirectory(dir)) Desktop.getDesktop().open(dir.toFile());
            }
        } catch (IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, "Couldn't open the folder:\n" + ex.getMessage());
        }
    }

    private void cleanGone() {
        List<Entry> gone = all.stream().filter(e -> e.gone).toList();
        if (gone.isEmpty()) {
            JOptionPane.showMessageDialog(this, "No gone entries. (Refresh checks the disk.)");
            return;
        }
        if (JOptionPane.showConfirmDialog(this, "Remove " + gone.size() + " entries for files that no longer exist?",
                "Clean up gone", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        index.remove(keys(gone));
        syncThenReload("Saving...");
    }

    private void deleteType() {
        JComboBox<FileKind> box = new JComboBox<>(FileKind.values());
        box.setSelectedItem(selectedType() != null ? selectedType() : FileKind.CACHE);
        String program = selectedProgram();
        String scope = program == null ? "all programs" : program;
        if (JOptionPane.showConfirmDialog(this, box, "Delete all of type (" + scope + ")", JOptionPane.OK_CANCEL_OPTION)
                != JOptionPane.OK_OPTION) return;
        FileKind t = (FileKind) box.getSelectedItem();
        bulkDelete(e -> (program == null || e.programs.contains(program)) && e.type == t, program,
                "Delete all " + t + " for " + scope);
    }

    private void deleteProgram() {
        String program = selectedProgram();
        if (program == null) {
            List<String> names = new ArrayList<>(programSizes.keySet());
            if (names.isEmpty()) return;
            Object pick = JOptionPane.showInputDialog(this, "Program:", "Delete everything for program",
                    JOptionPane.QUESTION_MESSAGE, null, names.toArray(), names.get(0));
            if (pick == null) return;
            program = (String) pick;
        }
        String p = program;
        bulkDelete(e -> e.programs.contains(p), p, "Delete everything for " + p);
    }

    private void deleteOlder() {
        String s = JOptionPane.showInputDialog(this, "Delete items (matching the current filters) last written more than N days ago.\nN:", "30");
        if (s == null) return;
        int days;
        try {
            days = Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return;
        }
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        Predicate<Entry> f = filter();
        bulkDelete(e -> f.test(e) && e.lastWrite > 0 && e.lastWrite < cutoff, selectedProgram(),
                "Delete items older than " + days + " days");
    }

    /** Bulk deletes leave out unconfirmed discovered items. */
    private void bulkDelete(Predicate<Entry> which, String program, String title) {
        List<Entry> matching = all.stream().filter(which).toList();
        List<Entry> ok = matching.stream().filter(Entry::bulkDeletable).toList();
        int unconfirmed = matching.size() - ok.size();
        if (ok.isEmpty()) {
            JOptionPane.showMessageDialog(this, unconfirmed > 0
                    ? unconfirmed + " matching items are unconfirmed discoveries. Confirm them first."
                    : "Nothing matches.");
            return;
        }
        delete(ok, program, unconfirmed > 0 ? title + "  (" + unconfirmed + " unconfirmed left out)" : title);
    }

    private void delete(List<Entry> entries, String program, String title) {
        if (entries.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Select one or more rows first.");
            return;
        }
        background("Checking...", () -> Deleter.plan(entries, program, index), items -> {
            boolean[] opts = confirmDelete(title, items);
            if (opts == null) return;
            background("Deleting...", () -> Deleter.execute(items, opts[0], opts[1], index), r -> {
                reload();
                StringBuilder sb = new StringBuilder();
                sb.append("Deleted ").append(r.deleted()).append(" (").append(PathUtil.humanSize(r.bytes())).append(")");
                if (r.unlinked() > 0) sb.append(", detached ").append(r.unlinked()).append(" shared");
                if (r.forgotten() > 0) sb.append(", dropped ").append(r.forgotten()).append(" missing");
                if (r.skipped() > 0) sb.append(", skipped ").append(r.skipped());
                sb.append('.');
                if (!r.errors().isEmpty()) {
                    sb.append("\n\nProblems:\n");
                    r.errors().stream().limit(20).forEach(x -> sb.append(x).append('\n'));
                    if (r.errors().size() > 20) sb.append("... and ").append(r.errors().size() - 20).append(" more");
                }
                JOptionPane.showMessageDialog(this, sb.toString(), title,
                        r.errors().isEmpty() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
            });
        });
    }

    /** Preview dialog. @return {includeChanged, permanent}, or null when cancelled or nothing to do */
    private boolean[] confirmDelete(String title, List<Deleter.Item> items) {
        int del = 0, changed = 0, blocked = 0, unlink = 0, forget = 0;
        long bytes = 0;
        Set<String> affected = new HashSet<>();
        StringBuilder list = new StringBuilder();
        for (Deleter.Item it : items) {
            Entry e = it.entry;
            affected.addAll(e.programs);
            switch (it.action) {
                case UNLINK -> {
                    unlink++;
                    list.append("KEEP     ").append(e.path).append("   (still used by ").append(String.join(", ", it.others)).append(")\n");
                }
                case FORGET -> {
                    forget++;
                    list.append("MISSING  ").append(e.path).append('\n');
                }
                case DELETE -> {
                    if (it.blocked != null) {
                        blocked++;
                        list.append("BLOCKED  ").append(e.path).append("   (").append(it.blocked).append(")\n");
                        continue;
                    }
                    if (it.changed) changed++;
                    else {
                        del++;
                        bytes += e.size;
                    }
                    list.append(it.changed ? "CHANGED  " : "DELETE   ").append(e.path).append(e.dir ? "/" : "")
                            .append("   ").append(PathUtil.humanSize(e.size));
                    if (!it.others.isEmpty()) list.append("   also used by ").append(String.join(", ", it.others));
                    list.append('\n');
                }
            }
        }
        if (del + changed + unlink + forget == 0) {
            JOptionPane.showMessageDialog(this, "Nothing can be deleted:\n\n" + list, title, JOptionPane.WARNING_MESSAGE);
            return null;
        }

        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        StringBuilder head = new StringBuilder("<html>");
        head.append("Delete ").append(del).append(" item(s), ").append(PathUtil.humanSize(bytes));
        if (changed > 0) head.append("<br>").append(changed).append(" changed since recorded (left out unless ticked below)");
        if (unlink > 0) head.append("<br>").append(unlink).append(" shared with other programs: kept, only detached");
        if (forget > 0) head.append("<br>").append(forget).append(" already missing: entry dropped");
        if (blocked > 0) head.append("<br>").append(blocked).append(" blocked for safety");
        head.append("</html>");
        panel.add(left(new JLabel(head.toString())));

        List<String> running = new ArrayList<>();
        for (String name : affected) {
            Index.Program p = index.program(name);
            if (p != null && p.probablyRunning()) running.add(name);
        }
        if (!running.isEmpty()) {
            JLabel warn = new JLabel("Running now: " + String.join(", ", running) + ". Files may be in use or come back.");
            warn.setForeground(new Color(0xB00020));
            panel.add(left(warn));
        }

        JTextArea area = new JTextArea(list.toString());
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane sp = new JScrollPane(area);
        sp.setPreferredSize(new Dimension(900, 320));
        panel.add(left(sp));

        JCheckBox includeChanged = new JCheckBox("Also delete the " + changed + " changed item(s)");
        if (changed > 0) panel.add(left(includeChanged));
        boolean trash = Deleter.trashSupported();
        JCheckBox permanent = new JCheckBox(trash ? "Delete permanently (skip the recycle bin)"
                : "Delete permanently (the recycle bin isn't available here)");
        if (!trash) {
            permanent.setSelected(true);
            permanent.setEnabled(false);
        }
        panel.add(left(permanent));

        int r = JOptionPane.showConfirmDialog(this, panel, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        return r == JOptionPane.OK_OPTION ? new boolean[]{includeChanged.isSelected(), permanent.isSelected()} : null;
    }

    private static JComponent left(JComponent c) {
        c.setAlignmentX(Component.LEFT_ALIGNMENT);
        return c;
    }

}
