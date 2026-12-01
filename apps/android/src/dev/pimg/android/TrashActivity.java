package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class TrashActivity extends Activity {
  Store store;
  LocalTrash trash;
  String taskId = "", exportKey = "", exportFile = "", exportHash = "";
  TextView status;
  LinearLayout rows;
  final Set<String> selected = new LinkedHashSet<>();
  final ExecutorService worker = Executors.newSingleThreadExecutor();
  boolean busy;

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    store = new Store(this);
    trash = new LocalTrash(this, store);
    if (saved != null) {
      taskId = saved.getString("task", "");
      exportKey = saved.getString("export_key", "");
      exportFile = saved.getString("export_file", "");
      exportHash = saved.getString("export_hash", "");
    }
    LinearLayout root = new LinearLayout(this);
    root.setPadding(16, 12, 16, 12);
    root.setOrientation(1);
    setContentView(root);
    status = new TextView(this);
    status.setText("本地回收站：系统文件可能约30天自动删除；Pimg私有备份不自动过期。卸载/清数据会丢失私有备份，回收不会承诺释放空间。NAS不删除。");
    root.addView(status);
    ScrollView scroll = new ScrollView(this);
    rows = new LinearLayout(this);
    rows.setOrientation(1);
    scroll.addView(rows);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    button(root, "还原所选", () -> confirm(true, new ArrayList<>(selected)));
    button(root, "未完成操作 / 恢复", this::recovery);
    button(root, "导出所选备份", this::exportBackup);
    button(root, "全部备份历史 / 导出", this::history);
    button(root, "刷新", this::refresh);
    button(root, "返回", this::finish);
    refresh();
    ArrayList<String> incoming = getIntent().getStringArrayListExtra("ids");
    if (saved == null && incoming != null && !incoming.isEmpty()) confirm(false, incoming);
  }

  void button(LinearLayout parent, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    parent.addView(b);
  }

  void refresh() {
    if (store == null) return;
    try {
      rows.removeAllViews();
      for (JSONObject a :
          store.query("SELECT id,name,size,tags FROM assets WHERE trashed=1 ORDER BY rowid DESC")) {
        CheckBox item = new CheckBox(this);
        String id = a.getString("id");
        item.setText(
            a.getString("name")
                + "\n"
                + String.join(" / ", store.groups(id))
                + " · "
                + a.getString("tags"));
        item.setChecked(selected.contains(id));
        item.setOnCheckedChangeListener(
            (b, on) -> {
              if (on) selected.add(id);
              else selected.remove(id);
            });
        rows.addView(item);
      }
      if (rows.getChildCount() == 0) {
        TextView empty = new TextView(this);
        empty.setText("回收站为空；未完成的系统操作请点恢复。");
        rows.addView(empty);
      }
    } catch (Exception e) {
      error(e);
    }
  }

  void error(Exception e) {
    if (isDestroyed()) return;
    status.setText(TransferEngine.friendly(e));
    new AlertDialog.Builder(this)
        .setTitle("回收站操作未完成")
        .setMessage(TransferEngine.friendly(e) + "\n文件/备份与恢复记录保留，不会将部分操作标为成功。")
        .setPositiveButton("知道了", null)
        .show();
  }

  void confirm(boolean restore, List<String> ids) {
    if (busy) return;
    if (ids.isEmpty()) {
      status.setText("先选择素材");
      return;
    }
    try {
      long bytes = 0;
      for (String id : ids)
        for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=?", id)) {
          JSONObject meta = trash.meta(cp.getString("uri"));
          if (meta != null) bytes += meta.optLong("size");
        }
      new AlertDialog.Builder(this)
          .setTitle(restore ? "还原整份素材？" : "移入本地回收站？")
          .setMessage(
              ids.size()
                  + "份素材，影响原相册和全部组的真实文件，已登记副本约"
                  + android.text.format.Formatter.formatFileSize(this, bytes)
                  + "。"
                  + (restore
                      ? "保留原ID、标签与全部组。系统URI尚在则请求还原；已过期时用私有备份在原卷/目录重建，遇同名冲突拒绝，不覆盖。"
                      : "先保存完整原字节私有备份，再请求系统回收。系统通常约30天删除回收文件，但Pimg备份不自动过期；备份额外占空间，回收不承诺释放空间。卸载Pimg/清应用数据将丢失这些备份。")
                  + "\n失败保留恢复记录；NAS不会删除。每批最多72素材/1000文件。")
          .setNegativeButton("取消", (d, w) -> returnToViewer())
          .setOnCancelListener(d -> returnToViewer())
          .setPositiveButton(restore ? "准备还原" : "备份并回收", (d, w) -> prepare(ids, restore))
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  interface Work {
    void run() throws Exception;
  }

  private boolean returnToViewer() {
    if (!getIntent().getBooleanExtra("returnToViewer", false)) return false;
    finish();
    return true;
  }

  void background(Work work) {
    if (busy) return;
    busy = true;
    worker.execute(
        () -> {
          try {
            work.run();
          } catch (Exception e) {
            runOnUiThread(() -> error(e));
          } finally {
            runOnUiThread(() -> busy = false);
          }
        });
  }

  void prepare(List<String> ids, boolean restore) {
    try {
      if (trash.needsLocation(ids)
          && checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
              != PackageManager.PERMISSION_GRANTED) {
        new AlertDialog.Builder(this)
            .setMessage("为保全外部照片完整原字节，需要媒体位置读取许可。拒绝后原件不变；授权后请重新选择回收。不上传备份或位置。")
            .setPositiveButton(
                "系统授权",
                (d, w) ->
                    requestPermissions(
                        new String[] {android.Manifest.permission.ACCESS_MEDIA_LOCATION}, 81))
            .setNegativeButton("取消", null)
            .show();
        return;
      }
    } catch (Exception e) {
      error(e);
      return;
    }
    background(
        () -> {
          taskId = trash.prepare(ids, restore);
          runOnUiThread(this::authorize);
        });
  }

  void authorize() {
    if (isDestroyed()) return;
    busy = false;
    background(
        () -> {
          JSONObject t = trash.task(taskId), p = new JSONObject(t.getString("payload"));
          List<Uri> uris = trash.requestUris(taskId);
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                try {
                  if (uris.isEmpty()) {
                    finishSystem();
                    return;
                  }
                  startIntentSenderForResult(
                      MediaStore.createTrashRequest(
                              getContentResolver(), uris, !p.getBoolean("restore"))
                          .getIntentSender(),
                      82,
                      null,
                      0,
                      0,
                      0);
                } catch (Exception e) {
                  error(e);
                }
              });
        });
  }

  void finishSystem() {
    busy = false;
    background(
        () -> {
          trash.complete(taskId);
          sendBroadcast(new Intent("dev.pimg.android.REFRESH").setPackage(getPackageName()));
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                if (returnToViewer()) return;
                selected.clear();
                refresh();
                status.setText("全部真实文件已核验，素材状态已提交；私有原件备份保留。");
                new AlertDialog.Builder(this)
                    .setMessage(status.getText())
                    .setPositiveButton("完成", null)
                    .show();
              });
        });
  }

  void history() {
    history(0);
  }

  void history(int offset) {
    try {
      List<JSONObject> records =
          store.query(
              "SELECT key,state,json_extract(payload,'$.asset.name') AS"
                  + " name,json_extract(payload,'$.created') AS created FROM trash_history ORDER BY"
                  + " rowid DESC LIMIT 72 OFFSET ?",
              Integer.toString(offset));
      String[] names = new String[records.size()];
      for (int i = 0; i < names.length; i++) {
        JSONObject p = records.get(i);
        names[i] =
            p.getString("name")
                + " · "
                + new java.util.Date(p.getLong("created"))
                + " · "
                + p.getString("state");
      }
      AlertDialog.Builder dialog =
          new AlertDialog.Builder(this)
              .setTitle("历次备份均保留，不自动清理")
              .setItems(
                  names,
                  (d, n) -> {
                    try {
                      JSONObject record =
                          store
                              .query(
                                  "SELECT payload FROM trash_history WHERE key=?",
                                  records.get(n).getString("key"))
                              .get(0);
                      chooseBackup(new JSONObject(record.getString("payload")));
                    } catch (Exception e) {
                      error(e);
                    }
                  })
              .setNegativeButton("关闭", null);
      if (records.size() == 72) dialog.setNeutralButton("更早备份", (d, w) -> history(offset + 72));
      if (offset > 0) dialog.setPositiveButton("较新备份", (d, w) -> history(Math.max(0, offset - 72)));
      dialog.show();
    } catch (Exception e) {
      error(e);
    }
  }

  void exportBackup() {
    if (selected.size() != 1) {
      status.setText("先勾选一份回收素材，或打开全部备份历史");
      return;
    }
    try {
      chooseBackup(trash.entry(selected.iterator().next()));
    } catch (Exception e) {
      error(e);
    }
  }

  void chooseBackup(JSONObject entry) throws Exception {
    JSONArray targets = entry.getJSONArray("targets");
    String[] names = new String[targets.length()];
    for (int i = 0; i < names.length; i++) {
      JSONObject m = targets.getJSONObject(i);
      names[i] =
          m.getString("path")
              + m.getString("name")
              + (m.optString("hash").isEmpty() ? " · 备份未完成" : "");
    }
    new AlertDialog.Builder(this)
        .setTitle("选择完整原字节备份")
        .setItems(
            names,
            (d, n) -> {
              try {
                JSONObject m = targets.getJSONObject(n);
                if (m.optString("hash").isEmpty())
                  throw new java.io.IOException("此备份未完成，不能作为已核验原件导出");
                exportKey = entry.getString("key");
                exportFile = m.getString("backup");
                exportHash = m.getString("hash");
                startActivityForResult(
                    new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(m.getString("mime"))
                        .putExtra(Intent.EXTRA_TITLE, "backup-" + m.getString("name")),
                    83);
              } catch (Exception e) {
                error(e);
              }
            })
        .setNegativeButton("关闭", null)
        .show();
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == 83 && result == RESULT_OK && data != null) {
      Uri target = data.getData();
      background(
          () -> {
            java.io.File file = new java.io.File(trash.directory(exportKey), exportFile);
            if (!trash.files.fileHash(file).equals(exportHash))
              throw new java.io.IOException("私有备份校验失败，未导出");
            try (java.io.InputStream in = new java.io.FileInputStream(file);
                java.io.OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
              if (out == null) throw new java.io.IOException("无法写入所选文档");
              ImageCrop.transfer(in, out);
            }
            try (java.io.InputStream in = getContentResolver().openInputStream(target)) {
              if (in == null || !Core.hash(in).sha256().equals(exportHash))
                throw new java.io.IOException("导出文件SHA校验失败，私有备份仍保留");
            }
            runOnUiThread(() -> status.setText("完整备份已导出并通过SHA校验；私有备份仍保留"));
          });
    }
    if (request == 82) {
      if (result == RESULT_OK) finishSystem();
      else status.setText("系统回收/还原请求未获同意；未标成功，请到未完成操作继续或撤回。原件备份保留。");
    }
  }

  void recovery() {
    try {
      List<JSONObject> tasks =
          store.query(
              "SELECT * FROM tasks WHERE type='trash' AND state!='done' ORDER BY updated DESC");
      String[] labels = new String[tasks.size()];
      for (int i = 0; i < labels.length; i++) {
        JSONObject p = new JSONObject(tasks.get(i).getString("payload"));
        labels[i] =
            (p.optBoolean("restore") ? "还原" : "回收")
                + " · "
                + p.optString("phase")
                + " · "
                + tasks.get(i).optString("error");
      }
      new AlertDialog.Builder(this)
          .setTitle("未完成操作")
          .setItems(
              labels,
              (d, n) -> {
                taskId = tasks.get(n).optString("id");
                new AlertDialog.Builder(this)
                    .setMessage("继续核对并请求系统完成；仅当系统尚未改变任何文件时才能撤回记录。部分变化需继续完成，备份始终保留。")
                    .setPositiveButton("继续", (a, b) -> authorize())
                    .setNegativeButton(
                        "撤回未改操作",
                        (a, b) ->
                            background(
                                () -> {
                                  trash.withdraw(taskId);
                                  runOnUiThread(() -> status.setText("已撤回，原文件与备份保留"));
                                }))
                    .setNeutralButton("关闭", null)
                    .show();
              })
          .setNegativeButton("关闭", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle b) {
    super.onSaveInstanceState(b);
    b.putString("task", taskId);
    b.putString("export_key", exportKey);
    b.putString("export_file", exportFile);
    b.putString("export_hash", exportHash);
  }

  @Override
  protected void onDestroy() {
    worker.execute(store::close);
    worker.shutdown();
    super.onDestroy();
  }
}
