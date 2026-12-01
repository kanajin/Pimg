package dev.pimg.android;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.FileNotFoundException;

/** Test APK only: a real SAF destination whose synthetic write operation fails. */
public final class ImageExportFailureProvider extends DocumentsProvider {
  static final String AUTHORITY = "dev.pimg.android.tests.image-export-failure";
  static final String LABEL = "Pimg image export failure test";
  static final String DOCUMENT = "synthetic-failure";
  private static final String[] ROOTS = {
    Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
    Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_AVAILABLE_BYTES
  };
  private static final String[] DOCUMENTS = {
    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
    Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_SUMMARY
  };

  @Override public boolean onCreate() { return true; }

  @Override public Cursor queryRoots(String[] projection) {
    MatrixCursor result = new MatrixCursor(projection == null ? ROOTS : projection);
    MatrixCursor.RowBuilder row = result.newRow();
    for (String column : result.getColumnNames()) row.add(switch (column) {
      case Root.COLUMN_ROOT_ID -> "failure-root";
      case Root.COLUMN_DOCUMENT_ID -> "root";
      case Root.COLUMN_TITLE -> LABEL;
      case Root.COLUMN_FLAGS -> Root.FLAG_SUPPORTS_CREATE | Root.FLAG_LOCAL_ONLY;
      case Root.COLUMN_MIME_TYPES -> "image/jpeg";
      case Root.COLUMN_AVAILABLE_BYTES -> 1024L * 1024 * 1024;
      default -> null;
    });
    return result;
  }

  private void document(MatrixCursor result, String id) {
    boolean root = id.equals("root");
    MatrixCursor.RowBuilder row = result.newRow();
    for (String column : result.getColumnNames()) row.add(switch (column) {
      case Document.COLUMN_DOCUMENT_ID -> id;
      case Document.COLUMN_DISPLAY_NAME -> root ? LABEL : "pimg-failed-export.jpg";
      case Document.COLUMN_MIME_TYPE -> root ? Document.MIME_TYPE_DIR : "image/jpeg";
      case Document.COLUMN_FLAGS -> root ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
      case Document.COLUMN_SIZE -> 0;
      case Document.COLUMN_SUMMARY -> "synthetic write failures=" + getContext().getSharedPreferences("failure", 0).getInt("writes", 0);
      default -> null;
    });
  }

  @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
    if (!id.equals("root") && !id.equals(DOCUMENT)) throw new FileNotFoundException(id);
    MatrixCursor result = new MatrixCursor(projection == null ? DOCUMENTS : projection);
    document(result, id);
    return result;
  }

  @Override public Cursor queryChildDocuments(String parent, String[] projection, String sort) {
    return new MatrixCursor(projection == null ? DOCUMENTS : projection);
  }

  @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
    if (!parent.equals("root") || !mime.equals("image/jpeg")) throw new FileNotFoundException("Unsupported synthetic destination");
    return DOCUMENT;
  }

  @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
    if (mode.contains("w")) {
      android.content.SharedPreferences p = getContext().getSharedPreferences("failure", 0);
      p.edit().putInt("writes", p.getInt("writes", 0) + 1).commit();
    }
    throw new FileNotFoundException("Pimg synthetic document write failure; no source bytes changed");
  }
}
