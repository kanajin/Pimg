package dev.pimg.android;

import android.content.*;
import android.database.*;
import android.database.sqlite.*;
import java.util.*;
import org.json.*;

final class Store extends SQLiteOpenHelper {
  Store(Context context) {
    super(context, "pimg.db", null, 10);
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE assets(id TEXT PRIMARY KEY,uri TEXT UNIQUE NOT NULL,name TEXT NOT NULL,mime"
            + " TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL DEFAULT 0,hash TEXT"
            + " NOT NULL DEFAULT '',tags TEXT NOT NULL DEFAULT '[]',available INTEGER NOT NULL"
            + " DEFAULT 1,trashed INTEGER NOT NULL DEFAULT 0)");
    db.execSQL("CREATE TABLE groups_table(name TEXT PRIMARY KEY COLLATE NOCASE)");
    db.execSQL(
        "CREATE TABLE copies(asset TEXT NOT NULL,group_name TEXT NOT NULL,uri TEXT NOT NULL,state"
            + " TEXT NOT NULL,content_hash TEXT NOT NULL DEFAULT '',managed INTEGER NOT NULL"
            + " DEFAULT 0,PRIMARY KEY(asset,group_name))");
    db.execSQL(
        "CREATE TABLE tasks(id TEXT PRIMARY KEY,type TEXT NOT NULL,asset TEXT NOT NULL,origin TEXT"
            + " NOT NULL,payload TEXT NOT NULL DEFAULT '{}',state TEXT NOT NULL DEFAULT"
            + " 'queued',error TEXT NOT NULL DEFAULT '',updated INTEGER NOT NULL)");
    db.execSQL(
        "CREATE TABLE remote(origin TEXT NOT NULL,id TEXT NOT NULL,hash TEXT NOT NULL,data TEXT NOT"
            + " NULL,PRIMARY KEY(origin,id))");
    db.execSQL("CREATE TABLE album_map(source TEXT PRIMARY KEY,group_name TEXT NOT NULL UNIQUE)");
    renameTable(db);
    autoTables(db);
    trashTable(db);
    db.execSQL("CREATE INDEX remote_hash ON remote(origin,hash)");
    db.execSQL("CREATE INDEX queue_state ON tasks(state,updated)");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int old, int next) {
    if (old < 2) db.execSQL("ALTER TABLE copies ADD COLUMN content_hash TEXT NOT NULL DEFAULT ''");
    if (old < 3)
      db.execSQL("CREATE TABLE album_map(source TEXT PRIMARY KEY,group_name TEXT NOT NULL UNIQUE)");
    if (old < 4) {
      db.execSQL("ALTER TABLE copies ADD COLUMN managed INTEGER NOT NULL DEFAULT 0");
      db.execSQL("UPDATE copies SET managed=1 WHERE content_hash!='' OR state='pending'");
    }
    if (old < 5) renameTable(db);
    if (old < 6) autoTables(db);
    if (old < 8) {
      db.execSQL("ALTER TABLE assets ADD COLUMN trashed INTEGER NOT NULL DEFAULT 0");
      trashTable(db);
    }
    if (next != 10) throw new IllegalStateException("数据库版本尚无迁移路径");
  }

  private void trashTable(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE trash_entries(asset TEXT PRIMARY KEY,payload TEXT NOT NULL,state TEXT NOT"
            + " NULL)");
    db.execSQL(
        "CREATE TABLE trash_history(key TEXT PRIMARY KEY,asset TEXT NOT NULL,payload TEXT NOT"
            + " NULL,state TEXT NOT NULL)");
    db.execSQL("CREATE TABLE logical_reads(uri TEXT PRIMARY KEY,raw_hash TEXT NOT NULL)");
  }

  void requireActive(String id) throws JSONException {
    if (asset(id).getInt("trashed") != 0)
      throw new IllegalArgumentException("素材在本地回收站，请先还原；不会上传或编辑回收项");
  }

  private void renameTable(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE rename_items(task TEXT NOT NULL,asset TEXT NOT NULL,uri TEXT NOT NULL,hash"
            + " TEXT NOT NULL,mime TEXT NOT NULL,display_name TEXT NOT NULL DEFAULT"
            + " '',volume_version TEXT NOT NULL DEFAULT '',PRIMARY KEY(task,asset))");
  }

  private void autoTables(SQLiteDatabase db) {
    db.execSQL("CREATE TABLE auto_state(id INTEGER PRIMARY KEY CHECK(id=1),payload TEXT NOT NULL)");
    db.execSQL(
        "CREATE TABLE auto_receipts(origin TEXT NOT NULL,asset TEXT NOT NULL,signature TEXT NOT"
            + " NULL,PRIMARY KEY(origin,asset))");
  }

  List<JSONObject> query(String sql, String... args) throws JSONException {
    return readRows(getReadableDatabase().rawQuery(sql, args));
  }

  private List<JSONObject> readRows(Cursor cursor) throws JSONException {
    List<JSONObject> rows = new ArrayList<>();
    try (Cursor c = cursor) {
      while (c.moveToNext()) {
        JSONObject row = new JSONObject();
        for (int i = 0; i < c.getColumnCount(); i++) {
          switch (c.getType(i)) {
            case Cursor.FIELD_TYPE_INTEGER:
              row.put(c.getColumnName(i), c.getLong(i));
              break;
            case Cursor.FIELD_TYPE_NULL:
              row.put(c.getColumnName(i), JSONObject.NULL);
              break;
            default:
              row.put(c.getColumnName(i), c.getString(i));
          }
        }
        rows.add(row);
      }
    }
    return rows;
  }

  List<JSONObject> localPage(String group, String search, int offset) throws JSONException {
    return readRows(localCursor("*", group, search, false, " LIMIT 73 OFFSET " + offset));
  }

  Cursor viewerIds(String group, String search, boolean photosOnly) {
    return localCursor("id", group, search, photosOnly, "");
  }

  private Cursor localCursor(String columns, String group, String search, boolean photosOnly, String limit) {
    String sql = "SELECT " + columns + " FROM assets WHERE available=1 AND trashed=0";
    ArrayList<String> args = new ArrayList<>();
    if (photosOnly) sql += " AND mime LIKE 'image/%'";
    if (!search.isEmpty()) {
      sql += " AND (instr(lower(name),lower(?))>0 OR instr(lower(tags),lower(?))>0)";
      args.add(search);
      args.add(search);
    }
    if (group.equals("__unorganized")) {
      sql += " AND (tags='[]' OR NOT EXISTS(SELECT 1 FROM copies WHERE asset=assets.id AND state='ready' AND group_name!=''))";
    } else if (!group.isEmpty()) {
      sql += " AND EXISTS(SELECT 1 FROM copies WHERE asset=assets.id AND state='ready' AND group_name=?)";
      args.add(group);
    }
    return getReadableDatabase().rawQuery(sql + " ORDER BY modified DESC, rowid DESC" + limit,
        args.toArray(new String[0]));
  }

  JSONObject asset(String id) throws JSONException {
    List<JSONObject> rows = query("SELECT * FROM assets WHERE id=?", id);
    if (rows.isEmpty()) throw new IllegalArgumentException("素材已不可用");
    return rows.get(0);
  }

  List<String> groups(String id) throws JSONException {
    List<String> out = new ArrayList<>();
    for (JSONObject j :
        query(
            "SELECT group_name FROM copies WHERE asset=? AND state='ready' AND group_name!='' ORDER"
                + " BY group_name",
            id)) out.add(j.getString("group_name"));
    return out;
  }

  void enqueue(String type, String id, String origin, JSONObject payload) throws JSONException {
    getWritableDatabase().beginTransaction();
    try {
      if (type.equals("rename")) {
        if (!query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty())
          throw new IllegalArgumentException("先完成或安全取消所有整理/传输任务，再改名分组");
      } else requireNoRename();
      if (type.equals("copy")
          || type.equals("remove")
          || type.equals("upload")
          || type.equals("auto_upload")) requireActive(id);
      if (!query(
              "SELECT id FROM tasks WHERE type=? AND asset=? AND origin=? AND state!='done' AND"
                  + " (? NOT IN ('copy','remove') OR json_extract(payload,'$.group')=?)",
              type,
              id,
              origin,
              type,
              payload.optString("group"))
          .isEmpty()) {
        getWritableDatabase().setTransactionSuccessful();
        return;
      }
      if (type.equals("remove")) {
        if (!query(
                "SELECT id FROM tasks WHERE state!='done' AND (asset=? OR type='download') LIMIT 1",
                id)
            .isEmpty()) throw new IllegalArgumentException("此素材有未完成整理/上传任务，或下载尚未完成；请先完成队列再移除分组");
      } else if (!query(
              "SELECT id FROM tasks WHERE type='remove' AND state!='done' AND (?='download' OR"
                  + " asset=?) LIMIT 1",
              type,
              id)
          .isEmpty()) throw new IllegalArgumentException("先完成本地移除分组任务，再归类或传输");
      ContentValues values = new ContentValues();
      values.put("id", UUID.randomUUID().toString());
      values.put("type", type);
      values.put("asset", id);
      values.put("origin", origin);
      values.put("payload", payload.toString());
      values.put("updated", System.currentTimeMillis());
      getWritableDatabase().insertOrThrow("tasks", null, values);
      getWritableDatabase().setTransactionSuccessful();
    } finally {
      getWritableDatabase().endTransaction();
    }
  }

  void enqueueCopies(List<String> ids, String name, boolean existingGroup) throws JSONException {
    name = Core.groupName(name);
    if (ids.isEmpty() || ids.size() > 72 || new java.util.HashSet<>(ids).size() != ids.size())
      throw new IllegalArgumentException("请选择本页1至72个不同素材");
    getWritableDatabase().beginTransaction();
    try {
      if (existingGroup && query("SELECT name FROM groups_table WHERE name=?", name).isEmpty())
        throw new IllegalArgumentException("目标分组已变化，请刷新后重试");
      for (String id : ids) enqueue("copy", id, "", new JSONObject().put("group", name));
      getWritableDatabase().setTransactionSuccessful();
    } finally {
      getWritableDatabase().endTransaction();
    }
  }

  void requireNoTrash() throws JSONException {
    if (!query("SELECT id FROM tasks WHERE type='trash' AND state!='done' LIMIT 1").isEmpty())
      throw new IllegalArgumentException("回收/还原未完成，本库整理与传输暂缓；请从回收站恢复");
  }

  void requireNoCrop() throws JSONException {
    requireNoTrash();
    if (!query(
            "SELECT id FROM tasks WHERE type IN ('crop','audio_edit','video_edit') AND"
                + " state!='done' LIMIT 1")
        .isEmpty())
      throw new IllegalArgumentException("媒体编辑未完成，本库整理和传输暂缓；请从相应图片/音频/视频编辑的恢复 / 旧版处理");
  }

  void requireNoRename() throws JSONException {
    requireNoCrop();
    if (!query("SELECT id FROM tasks WHERE type='rename' AND state!='done' LIMIT 1").isEmpty())
      throw new IllegalArgumentException("分组改名未完成，本库整理和传输暂缓；请从分组改名入口恢复或取消");
  }

  void requireNoRemoval(String id) throws JSONException {
    requireNoRename();
    if (!query("SELECT id FROM tasks WHERE asset=? AND type='remove' AND state!='done' LIMIT 1", id)
        .isEmpty()) throw new IllegalArgumentException("本地移除分组尚未完成，请先在队列恢复");
  }

  void task(String id, String state, JSONObject payload, String error) {
    getWritableDatabase()
        .execSQL(
            "UPDATE tasks SET state=CASE WHEN state IN ('paused','done') THEN state ELSE ?"
                + " END,payload=COALESCE(?,payload),error=?,updated=? WHERE id=? AND state!='done'"
                + " AND (type!='auto_upload' OR ? IS NULL OR"
                + " json_extract(payload,'$.auto_token')=json_extract(?,'$.auto_token'))",
            new Object[] {
              state,
              payload == null ? null : payload.toString(),
              error,
              System.currentTimeMillis(),
              id,
              payload == null ? null : payload.toString(),
              payload == null ? null : payload.toString()
            });
  }

  static List<String> strings(JSONArray array) throws JSONException {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
    return out;
  }
}
