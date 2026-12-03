package com.vellivex.messenger;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Android exposes just this fixed test tree, and only after the user selects it in DocumentsUI. */
public final class PickerFixtureDocumentsProvider extends DocumentsProvider {
    private static final String[] ROOT_COLUMNS = {Root.COLUMN_ROOT_ID, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_MIME_TYPES};
    private static final String[] DOCUMENT_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    public static final String ROOT_NAME = "Messenger test files";
    public static final String SHARE_NAME = "Shared QA folder";
    public static final String NESTED_NAME = "Nested QA folder";
    public static final String NOTE_NAME = "folder-fixture.txt";
    public static final String NOTE_TEXT = "Private selection from the folder fixture";

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, "root");
        row.add(Root.COLUMN_DOCUMENT_ID, "root");
        row.add(Root.COLUMN_TITLE, ROOT_NAME);
        row.add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_IS_CHILD);
        row.add(Root.COLUMN_ICON, android.R.drawable.ic_menu_agenda);
        row.add(Root.COLUMN_MIME_TYPES, "text/plain");
        return result;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sort) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection == null ? DOCUMENT_COLUMNS : projection);
        switch (parent) {
            case "root": add(result, "share"); break;
            case "share": add(result, "nested"); break;
            case "nested": add(result, "note"); break;
            default: throw new FileNotFoundException();
        }
        return result;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection == null ? DOCUMENT_COLUMNS : projection);
        add(result, id);
        return result;
    }

    private static void add(MatrixCursor result, String id) throws FileNotFoundException {
        String name;
        switch (id) {
            case "root": name = ROOT_NAME; break;
            case "share": name = SHARE_NAME; break;
            case "nested": name = NESTED_NAME; break;
            case "note": name = NOTE_NAME; break;
            default: throw new FileNotFoundException();
        }
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, id);
        row.add(Document.COLUMN_DISPLAY_NAME, name);
        row.add(Document.COLUMN_MIME_TYPE, id.equals("note") ? "text/plain" : Document.MIME_TYPE_DIR);
        row.add(Document.COLUMN_FLAGS, 0);
        row.add(Document.COLUMN_SIZE, id.equals("note") ? NOTE_TEXT.length() : null);
    }

    @Override public boolean isChildDocument(String parent, String child) {
        return ("root".equals(parent) && ("share".equals(child) || "nested".equals(child) || "note".equals(child)))
            || ("share".equals(parent) && ("nested".equals(child) || "note".equals(child)))
            || ("nested".equals(parent) && "note".equals(child));
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal cancellation)
            throws FileNotFoundException {
        if (!"note".equals(id) || !"r".equals(mode)) throw new FileNotFoundException();
        File file = new File(getContext().getCacheDir(), NOTE_NAME);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(NOTE_TEXT.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) { throw new FileNotFoundException("Could not create the synthetic note"); }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
