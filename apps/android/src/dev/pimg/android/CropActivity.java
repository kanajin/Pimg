package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Foreground editor; private journal survives activity and process recreation. */
public final class CropActivity extends Activity {
  Store store;
  ImageCrop crop;
  String id, taskId = "";
  TextView status;
  CropView canvas;
  EditText[] coordinates = new EditText[4];
  final ExecutorService worker = Executors.newSingleThreadExecutor();
  Bitmap preview;
  int width, height;
  boolean rollback, busy;

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    store = new Store(this);
    crop = new ImageCrop(this, store);
    id = getIntent().getStringExtra("id");
    if (state != null) {
      taskId = state.getString("task", "");
      rollback = state.getBoolean("rollback");
    }
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(1);
    root.setPadding(16, 12, 16, 12);
    setContentView(root);
    status = new TextView(this);
    status.setText("读取图片方向与裁剪预览…");
    root.addView(status);
    canvas = new CropView();
    root.addView(canvas, new LinearLayout.LayoutParams(-1, 0, 1));
    LinearLayout values = new LinearLayout(this);
    String[] labels = {"左", "上", "右", "下"};
    for (int i = 0; i < 4; i++) {
      coordinates[i] = new EditText(this);
      coordinates[i].setHint(labels[i]);
      coordinates[i].setContentDescription("裁剪" + labels[i]);
      coordinates[i].setInputType(InputType.TYPE_CLASS_NUMBER);
      values.addView(coordinates[i], new LinearLayout.LayoutParams(0, -2, 1));
    }
    root.addView(values);
    button(
        root,
        "应用像素坐标",
        () -> {
          try {
            canvas.rect = readRect();
            canvas.invalidate();
          } catch (Exception e) {
            error(e);
          }
        });
    LinearLayout actions = new LinearLayout(this);
    root.addView(actions);
    button(actions, "另存新素材", () -> confirm(false));
    button(actions, "覆盖所有副本", () -> confirm(true));
    LinearLayout recovery = new LinearLayout(this);
    root.addView(recovery);
    button(recovery, "恢复 / 旧版", this::recoveries);
    button(root, "导出旧版备份", this::exportBackup);
    button(recovery, "返回", this::finish);
    worker.execute(
        () -> {
          try {
            JSONObject asset = store.asset(id);
            Uri uri = Uri.parse(asset.getString("uri"));
            Bitmap b =
                ImageDecoder.decodeBitmap(
                    ImageDecoder.createSource(getContentResolver(), uri),
                    (d, info, s) -> {
                      if (info.isAnimated()) throw new IllegalArgumentException("动态图不支持裁剪；请用系统编辑器");
                      width = info.getSize().getWidth();
                      height = info.getSize().getHeight();
                      double scale = Math.min(1, 1536.0 / Math.max(width, height));
                      d.setTargetSize(
                          Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale)));
                      d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    });
            runOnUiThread(
                () -> {
                  if (isDestroyed()) {
                    b.recycle();
                    return;
                  }
                  preview = b;
                  canvas.rect = new Rect(0, 0, width, height);
                  if (state != null) {
                    int[] saved = state.getIntArray("rect");
                    if (saved != null)
                      canvas.rect = new Rect(saved[0], saved[1], saved[2], saved[3]);
                  }
                  fields();
                  canvas.invalidate();
                  status.setText(
                      "原图方向校正后 "
                          + width
                          + " × "
                          + height
                          + "；拖动框选或填写像素坐标。原图≤1600万、输出≤1600万像素，超限拒绝，不缩成预览尺寸。PNG另存；覆盖PNG/JPEG保持编码，JPEG质量95。输出不保留EXIF/GPS/内嵌描述，应用标签与组保留。");
                });
          } catch (Exception e) {
            runOnUiThread(() -> error(e));
          }
        });
  }

  void button(LinearLayout parent, String label, Runnable action) {
    Button b = new Button(this);
    b.setText(label);
    b.setOnClickListener(v -> action.run());
    parent.addView(
        b,
        new LinearLayout.LayoutParams(
            parent.getOrientation() == 0 ? 0 : -1, -2, parent.getOrientation() == 0 ? 1 : 0));
  }

  Rect readRect() {
    Rect r =
        new Rect(
            Integer.parseInt(coordinates[0].getText().toString()),
            Integer.parseInt(coordinates[1].getText().toString()),
            Integer.parseInt(coordinates[2].getText().toString()),
            Integer.parseInt(coordinates[3].getText().toString()));
    if (r.left < 0
        || r.top < 0
        || r.right > width
        || r.bottom > height
        || r.width() < 1
        || r.height() < 1) throw new IllegalArgumentException("裁剪像素坐标超出图片");
    return r;
  }

  void fields() {
    int[] n = {canvas.rect.left, canvas.rect.top, canvas.rect.right, canvas.rect.bottom};
    for (int i = 0; i < 4; i++) coordinates[i].setText(Integer.toString(n[i]));
  }

  void error(Exception e) {
    if (isDestroyed()) return;
    status.setText(TransferEngine.friendly(e));
    new AlertDialog.Builder(this)
        .setTitle("裁剪未完成")
        .setMessage(TransferEngine.friendly(e) + "\n已有原件与恢复记录保留；可从恢复 / 旧版继续。")
        .setPositiveButton("知道了", null)
        .show();
  }

  void confirm(boolean overwrite) {
    if (busy || preview == null) return;
    try {
      Rect rect = readRect();
      new AlertDialog.Builder(this)
          .setTitle(overwrite ? "覆盖此素材全部真实文件？" : "另存裁剪图片？")
          .setMessage(
              "输出 "
                  + rect.width()
                  + " × "
                  + rect.height()
                  + " 像素。"
                  + (overwrite
                      ? "保留素材ID、全部分组与标签；包括原相册，系统将请求写入同意。先备份原件，再逐份核验写入；未完成前暂停本库整理/传输。旧版留在应用内，可回退。"
                      : "新ID，继承分组与标签，PNG编码；不会改原件。")
                  + "\n不保留EXIF/GPS等内嵌元数据。原图超过1600万或输出超过1600万像素时拒绝，不自动降采样。")
          .setNegativeButton("取消", null)
          .setPositiveButton("准备保存", (d, w) -> prepare(rect, overwrite))
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  void prepare(Rect rect, boolean overwrite) {
    try {
      JSONObject meta = crop.metadata(store.asset(id).getString("uri"));
      boolean foreign = !getPackageName().equals(meta.getString("owner"));
      for (JSONObject row : store.query("SELECT uri FROM copies WHERE asset=?", id))
        foreign |= !getPackageName().equals(crop.metadata(row.getString("uri")).getString("owner"));
      if (overwrite
          && foreign
          && checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
              != PackageManager.PERMISSION_GRANTED) {
        new AlertDialog.Builder(this)
            .setMessage("为保留可恢复的完整原件字节，需要系统的媒体位置读取许可；不会上传位置。授权后请再次点保存。拒绝则不修改原件。")
            .setPositiveButton(
                "系统授权",
                (d, w) ->
                    requestPermissions(
                        new String[] {android.Manifest.permission.ACCESS_MEDIA_LOCATION}, 71))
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
          JSONObject task = crop.prepare(id, rect, overwrite);
          taskId = task.getString("id");
          rollback = false;
          runOnUiThread(this::authorize);
        });
  }

  interface Work {
    void run() throws Exception;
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

  void authorize() {
    if (isDestroyed()) return;
    try {
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0),
          p = new JSONObject(task.getString("payload"));
      java.util.List<Uri> uris = crop.permissionUris(p);
      if (!uris.isEmpty()) {
        startIntentSenderForResult(
            MediaStore.createWriteRequest(getContentResolver(), uris).getIntentSender(),
            72,
            null,
            0,
            0,
            0);
      } else execute();
    } catch (Exception e) {
      error(e);
    }
  }

  void execute() { // Preparation callback can arrive before its worker finally clears busy.
    busy = false;
    background(
        () -> {
          JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0);
          crop.run(task, rollback);
          JSONObject after =
              new JSONObject(
                  store
                      .query("SELECT payload FROM tasks WHERE id=?", taskId)
                      .get(0)
                      .getString("payload"));
          File shown = new File(crop.directory(taskId), rollback ? "original" : "edited");
          final int[] dimensions = new int[2];
          Bitmap updated =
              ImageDecoder.decodeBitmap(
                  ImageDecoder.createSource(shown),
                  (d, info, src) -> {
                    dimensions[0] = info.getSize().getWidth();
                    dimensions[1] = info.getSize().getHeight();
                    double factor = Math.min(1, 1536.0 / Math.max(dimensions[0], dimensions[1]));
                    d.setTargetSize(
                        Math.max(1, (int) (dimensions[0] * factor)),
                        Math.max(1, (int) (dimensions[1] * factor)));
                    d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                  });
          sendBroadcast(new Intent("dev.pimg.android.REFRESH").setPackage(getPackageName()));
          runOnUiThread(
              () -> {
                if (isDestroyed()) {
                  updated.recycle();
                  return;
                }
                if (preview != null) preview.recycle();
                preview = updated;
                width = dimensions[0];
                height = dimensions[1];
                canvas.rect = new Rect(0, 0, width, height);
                fields();
                canvas.invalidate();
                status.setText(rollback ? "已恢复旧版；素材ID、分组、标签保留" : "裁剪保存完成；原ID覆盖或新素材已记录，旧版备份保留");
                new AlertDialog.Builder(this)
                    .setMessage(status.getText())
                    .setPositiveButton("完成", (d, w) -> finish())
                    .show();
              });
        });
  }

  void exportBackup() {
    try {
      java.util.List<JSONObject> tasks =
          store.query(
              "SELECT * FROM tasks WHERE type='crop' AND asset=? ORDER BY updated DESC LIMIT 30",
              id);
      String[] labels = new String[tasks.size()];
      for (int i = 0; i < labels.length; i++) labels[i] = tasks.get(i).optString("id");
      new AlertDialog.Builder(this)
          .setTitle("选择备份记录，导出完整原件字节")
          .setItems(
              labels,
              (d, n) -> {
                taskId = labels[n];
                try {
                  JSONObject p = new JSONObject(tasks.get(n).getString("payload"));
                  if (!p.optBoolean("overwrite"))
                    throw new IOException("另存未覆盖原件；请使用原素材的原件，避免将脱敏读取版本当完整备份");
                  String name = p.getJSONObject("asset_snapshot").getString("name");
                  startActivityForResult(
                      new Intent(Intent.ACTION_CREATE_DOCUMENT)
                          .setType(p.getJSONObject("asset_snapshot").getString("mime"))
                          .addCategory(Intent.CATEGORY_OPENABLE)
                          .putExtra(Intent.EXTRA_TITLE, "original-" + name),
                      74);
                } catch (Exception e) {
                  error(e);
                }
              })
          .setNegativeButton("关闭", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == 74 && result == RESULT_OK && data != null) {
      Uri target = data.getData();
      background(
          () -> {
            JSONObject p =
                new JSONObject(
                    store
                        .query("SELECT payload FROM tasks WHERE id=?", taskId)
                        .get(0)
                        .getString("payload"));
            File file = new File(crop.directory(taskId), "original");
            if (!crop.fileHash(file).equals(p.getString("raw_hash")))
              throw new IOException("备份未通过校验，未导出");
            try (InputStream in = new FileInputStream(file);
                OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
              if (out == null) throw new IOException("无法写入所选导出位置");
              ImageCrop.transfer(in, out);
            }
            runOnUiThread(() -> status.setText("完整旧版原件已导出；应用内备份仍保留"));
          });
    }
    if (request == 72) {
      if (result == RESULT_OK) execute();
      else status.setText("系统写入授权已拒绝，未执行覆盖；准备记录与原件保留，可继续或取消。");
    }
  }

  void recoveries() {
    try {
      java.util.List<JSONObject> tasks =
          store.query(
              "SELECT * FROM tasks WHERE type='crop' AND asset=? ORDER BY updated DESC LIMIT 30",
              id);
      String[] labels = new String[tasks.size()];
      for (int i = 0; i < labels.length; i++) {
        JSONObject p = new JSONObject(tasks.get(i).getString("payload"));
        labels[i] =
            p.optString("phase")
                + " · "
                + (p.optBoolean("overwrite") ? "覆盖" : "另存")
                + " · "
                + tasks.get(i).getString("error");
      }
      new AlertDialog.Builder(this)
          .setTitle("裁剪记录与旧版（最近30项）")
          .setItems(
              labels,
              (d, n) -> {
                JSONObject t = tasks.get(n);
                taskId = t.optString("id");
                new AlertDialog.Builder(this)
                    .setMessage("继续未完成裁剪，或把已记录的全部副本恢复为私有备份中的旧字节。外部内容冲突时拒绝。取消仅限尚未写入。备份不会自动清除。")
                    .setPositiveButton(
                        "继续裁剪",
                        (x, y) -> {
                          rollback = false;
                          authorize();
                        })
                    .setNeutralButton(
                        "恢复旧版",
                        (x, y) -> {
                          rollback = true;
                          authorize();
                        })
                    .setNegativeButton(
                        "取消未写任务",
                        (x, y) -> {
                          try {
                            crop.cancel(taskId);
                            status.setText("已取消，原件保留");
                          } catch (Exception e) {
                            error(e);
                          }
                        })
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
    b.putBoolean("rollback", rollback);
    Rect r = canvas.rect;
    b.putIntArray("rect", new int[] {r.left, r.top, r.right, r.bottom});
  }

  @Override
  protected void onDestroy() {
    worker.shutdown();
    canvas.setBackground(null);
    if (preview != null) {
      preview.recycle();
      preview = null;
    }
    super.onDestroy();
  }

  final class CropView extends View {
    Rect rect = new Rect();
    RectF display = new RectF();
    Paint paint = new Paint(3);
    float startX, startY;

    CropView() {
      super(CropActivity.this);
      setContentDescription("图片裁剪框，拖动重新选择区域");
    }

    @Override
    protected void onDraw(Canvas c) {
      super.onDraw(c);
      if (preview == null) return;
      float scale = Math.min(getWidth() / (float) width, getHeight() / (float) height);
      float w = width * scale, h = height * scale;
      display.set(
          (getWidth() - w) / 2, (getHeight() - h) / 2, (getWidth() + w) / 2, (getHeight() + h) / 2);
      c.drawBitmap(preview, null, display, paint);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(4);
      paint.setColor(Color.YELLOW);
      c.drawRect(
          display.left + rect.left * scale,
          display.top + rect.top * scale,
          display.left + rect.right * scale,
          display.top + rect.bottom * scale,
          paint);
      paint.setStyle(Paint.Style.FILL);
    }

    @Override
    public boolean onTouchEvent(android.view.MotionEvent e) {
      if (preview == null || busy) return false;
      float x = Math.max(0, Math.min(width, (e.getX() - display.left) * width / display.width())),
          y = Math.max(0, Math.min(height, (e.getY() - display.top) * height / display.height()));
      if (e.getAction() == MotionEvent.ACTION_DOWN) {
        startX = x;
        startY = y;
        return true;
      }
      if (e.getAction() == MotionEvent.ACTION_MOVE || e.getAction() == MotionEvent.ACTION_UP) {
        rect.set(
            (int) Math.min(x, startX),
            (int) Math.min(y, startY),
            Math.min(width, Math.max((int) x, (int) startX) + 1),
            Math.min(height, Math.max((int) y, (int) startY) + 1));
        fields();
        invalidate();
        return true;
      }
      return true;
    }
  }
}
