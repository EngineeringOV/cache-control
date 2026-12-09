package cachecontrol;

import java.util.ArrayList;
import java.util.List;
import javax.swing.table.AbstractTableModel;

/** Rows of the manager window's table: the entries that pass the current filters. */
final class FileTableModel extends AbstractTableModel {
    static final int PATH = 0, PROGRAMS = 1, TYPE = 2, SIZE = 3, LAST_WRITE = 4, SOURCE = 5;
    private static final String[] NAMES = {"Path", "Program", "FileKind", "Size", "Last write", "Source"};

    private List<Entry> rows = new ArrayList<>();

    void setRows(List<Entry> rows) {
        this.rows = new ArrayList<>(rows);
        fireTableDataChanged();
    }

    Entry row(int modelIndex) {
        return rows.get(modelIndex);
    }

    List<Entry> rows() {
        return rows;
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return NAMES.length;
    }

    @Override
    public String getColumnName(int c) {
        return NAMES[c];
    }

    @Override
    public Class<?> getColumnClass(int c) {
        return switch (c) {
            case SIZE, LAST_WRITE -> Long.class;
            case TYPE -> FileKind.class;
            default -> String.class;
        };
    }

    @Override
    public Object getValueAt(int r, int c) {
        Entry e = rows.get(r);
        return switch (c) {
            case PATH -> e.dir ? e.path + "/" : e.path;
            case PROGRAMS -> String.join(", ", e.programs);
            case TYPE -> e.type;
            case SIZE -> e.size;
            case LAST_WRITE -> e.lastWrite;
            case SOURCE -> {
                String s = e.source == Entry.Source.RECORDED ? "recorded" : e.confirmed ? "discovered" : "discovered (unconfirmed)";
                yield e.gone ? s + ", gone" : s;
            }
            default -> "";
        };
    }
}
