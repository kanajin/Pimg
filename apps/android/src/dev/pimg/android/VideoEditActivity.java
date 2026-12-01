package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.InputType;
import android.widget.*;
import java.io.*;
import java.math.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Millisecond range editor with explicit sequence and inherited-target semantics. */
public final class VideoEditActivity extends Activity {
  Store store;
  VideoEdit edit;
  TextView status;
  EditText outputWidth, outputHeight, targetMiB;
  CheckBox sound;
  android.graphics.Bitmap cropPreview;
  AlertDialog cropDialog;
  LinearLayout list;
  JSONArray clips = new JSONArray();
  final List<EditText[]> fields = new ArrayList<>();
  final ExecutorService worker = Executors.newSingleThreadExecutor();
  String taskId = "", resultId = "";
  boolean busy, rollback;
  long workEpoch;
  volatile Thread activeThread;

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    store = new Store(this);
    edit = new VideoEdit(this, store);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(1);
    root.setPadding(16, 12, 16, 12);
    setContentView(root);
    status = new TextView(this);
    status.setText("按顺序截取与拼接。首段决定覆盖目标与继承来源。");
    root.addView(status);
    TextView outputLabels = new TextView(this);
    outputLabels.setText("输出宽 × 高 · 目标MiB（0为自动）");
    root.addView(outputLabels);
    LinearLayout formats = new LinearLayout(this);
    root.addView(formats);
    outputWidth = number(formats, "输出宽", "1280");
    outputHeight = number(formats, "输出高", "720");
    targetMiB = number(formats, "目标MiB，0自动", "0");
    sound = new CheckBox(this);
    sound.setText("保留声音");
    sound.setChecked(true);
    root.addView(sound);
    button(formats, "格式与限制", this::limits);
    ScrollView scroll = new ScrollView(this);
    list = new LinearLayout(this);
    list.setOrientation(1);
    scroll.addView(list);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    LinearLayout actions = new LinearLayout(this);
    root.addView(actions);
    button(actions, "另存为新素材", () -> confirm(false));
    button(actions, "覆盖首段素材", () -> confirm(true));
    LinearLayout recovery = new LinearLayout(this);
    root.addView(recovery);
    button(recovery, "恢复 / 旧版", () -> history(0));
    button(
        recovery,
        "播放已保存结果",
        () -> {
          if (!resultId.isEmpty())
            startActivity(
                new Intent(this, PreviewActivity.class)
                    .putExtra("id", resultId)
                    .putStringArrayListExtra("ids", new ArrayList<>(List.of(resultId))));
          else status.setText("先保存成功，再播放结果");
        });
    LinearLayout utility = new LinearLayout(this);
    root.addView(utility);
    button(
        utility,
        "暂停处理",
        () -> {
          Thread active = activeThread;
          if (active != null) {
            active.interrupt();
            status.setText("正在暂停；已写入的部分保留恢复记录，不能直接丢弃");
          }
        });
    button(utility, "返回", this::finish);
    if (saved != null) {
      outputWidth.setText(saved.getString("width", "1280"));
      outputHeight.setText(saved.getString("height", "720"));
      targetMiB.setText(saved.getString("target", "0"));
      sound.setChecked(saved.getBoolean("sound", true));
      taskId = saved.getString("task", "");
      rollback = saved.getBoolean("rollback");
      resultId = saved.getString("result", "");
      try {
        clips = new JSONArray(saved.getString("clips", "[]"));
        render();
      } catch (Exception e) {
        error(e);
      }
      return;
    }
    ArrayList<String> ids = getIntent().getStringArrayListExtra("ids");
    background(
        () -> {
          if (ids == null || ids.isEmpty() || ids.size() > 16)
            throw new IOException("先在本机选择1–16份视频，可在这里调整顺序和复制片段");
          JSONArray next = new JSONArray();
          for (String id : ids) {
            store.requireActive(id);
            JSONObject asset = store.asset(id);
            if (!asset.getString("mime").startsWith("video/"))
              throw new IOException("所选包含非视频，请重新选择");
            VideoInfo.Info info = VideoInfo.inspect(this, Uri.parse(asset.getString("uri")));
            next.put(
                new JSONObject()
                    .put("id", id)
                    .put("name", asset.getString("name"))
                    .put("startText", "0.000")
                    .put("endText", seconds(info.durationUs() / 1000))
                    .put("duration", info.durationUs() / 1000)
                    .put("displayWidth", info.displayWidth())
                    .put("displayHeight", info.displayHeight())
                    .put("x", 0)
                    .put("y", 0)
                    .put("width", info.displayWidth())
                    .put("height", info.displayHeight()));
          }
          runOnUiThread(
              () -> {
                if (!isDestroyed()) {
                  clips = next;
                  render();
                }
              });
        });
  }

  static String friendlyName(String name) {
    return name.replaceFirst(
        "(?i)^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}[-_]", "");
  }

  EditText number(LinearLayout parent, String label, String value) {
    EditText field = new EditText(this);
    field.setHint(label);
    field.setContentDescription(label);
    field.setInputType(InputType.TYPE_CLASS_NUMBER);
    field.setText(value);
    parent.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
    return field;
  }

  void limits() {
    new AlertDialog.Builder(this)
        .setTitle("格式与限制")
        .setMessage(
            "输出MP4（H.264/30fps，声音为AAC双声道）；输入需系统可解码的单视频轨，最多一条声音。支持SDR/8位、方形像素与0/90/180/270度旋转；HDR、高位深、非方形像素和不明确的可见区域会拒绝。输入最多4K，输出最多1920×1080或1080×1920且尺寸为偶数。不同画面比例用黑边保留，不拉伸。\n"
                + "时间按真实帧时间戳转换，不加速；片段至少34毫秒，最多16段/60分钟，不同来源快照合计2GiB。画面间隙超过1秒或首段缺画面会拒绝。带正起始偏移的声音以实际解码时间轴填入原有空白；不支持的声音间隙不静默修补。AAC在当前API34模拟器观察到约43毫秒编码延迟，实际手机未测、额外时长≤100毫秒，不是样本精确音频剪辑。\n"
                + "目标体积填MiB，0表示自动；最多两轮编码，实际文件必须不超过目标才发布，不能保证任意低目标或手机速度。覆盖仅原MP4、保持全部组与ID。另存继承首段分组/标签；输出不保留GPS、内嵌标题/封面。覆盖前留完整旧版，备份不自动删除；卸载/清数据会丢失，请按需导出。")
        .setPositiveButton("关闭", null)
        .show();
  }

  static String seconds(long millis) {
    return String.format(Locale.ROOT, "%d.%03d", millis / 1000, millis % 1000);
  }

  static long millis(String value) {
    try {
      return new BigDecimal(value).movePointRight(3).longValueExact();
    } catch (Exception e) {
      throw new IllegalArgumentException("时间以秒填写，最多3位小数，例如1.250");
    }
  }

  void button(LinearLayout parent, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setTextSize(12);
    b.setOnClickListener(v -> action.run());
    parent.addView(
        b,
        new LinearLayout.LayoutParams(
            parent.getOrientation() == 0 ? 0 : -1, -2, parent.getOrientation() == 0 ? 1 : 0));
  }

  void drafts() throws JSONException {
    for (int i = 0; i < fields.size(); i++) {
      clips
          .getJSONObject(i)
          .put("startText", fields.get(i)[0].getText().toString())
          .put("endText", fields.get(i)[1].getText().toString());
    }
  }

  JSONArray ranges() throws Exception {
    drafts();
    JSONArray result = new JSONArray();
    for (int i = 0; i < clips.length(); i++) {
      JSONObject c = clips.getJSONObject(i);
      long start = millis(c.getString("startText")), end = millis(c.getString("endText"));
      if (start < 0 || end <= start || end > c.getLong("duration"))
        throw new IOException("第" + (i + 1) + "段起止超出时长");
      result.put(
          new JSONObject()
              .put("id", c.getString("id"))
              .put("start", start)
              .put("end", end)
              .put("x", c.getInt("x"))
              .put("y", c.getInt("y"))
              .put("width", c.getInt("width"))
              .put("height", c.getInt("height")));
    }
    return result;
  }

  void render() {
    if (isDestroyed()) return;
    list.removeAllViews();
    fields.clear();
    try {
      for (int i = 0; i < clips.length(); i++) {
        final int index = i;
        JSONObject c = clips.getJSONObject(i);
        TextView name = new TextView(this);
        name.setText(
            (i + 1)
                + " · "
                + friendlyName(c.getString("name"))
                + "\n"
                + seconds(c.getLong("duration"))
                + "秒"
                + (i == 0 ? " · 覆盖/继承目标" : " · 只读输入"));
        name.setOnLongClickListener(
            v -> {
              new AlertDialog.Builder(this)
                  .setTitle("片段详情")
                  .setMessage(
                      c.optString("name")
                          + "\n"
                          + c.optInt("displayWidth")
                          + " × "
                          + c.optInt("displayHeight"))
                  .setPositiveButton("关闭", null)
                  .show();
              return true;
            });
        list.addView(name);
        TextView rangeLabel = new TextView(this);
        rangeLabel.setText("开始秒                         结束秒");
        list.addView(rangeLabel);
        LinearLayout times = new LinearLayout(this);
        list.addView(times);
        EditText[] row = new EditText[2];
        for (int n = 0; n < 2; n++) {
          EditText value = new EditText(this);
          value.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
          value.setContentDescription("片段" + (i + 1) + (n == 0 ? "开始秒" : "结束秒"));
          value.setText(c.getString(n == 0 ? "startText" : "endText"));
          times.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
          row[n] = value;
        }
        fields.add(row);
        button(list, "画面裁剪 · " + c.optInt("width") + " × " + c.optInt("height"), () -> crop(index));
        LinearLayout controls = new LinearLayout(this);
        list.addView(controls);
        button(controls, "上移", () -> move(index, -1));
        button(controls, "下移", () -> move(index, 1));
        button(
            controls,
            "复制片段",
            () -> {
              if (busy) return;
              try {
                drafts();
                if (clips.length() >= 16) throw new IOException("最多16段");
                clips.put(new JSONObject(clips.getJSONObject(index).toString()));
                render();
              } catch (Exception e) {
                error(e);
              }
            });
        button(
            controls,
            "移除片段",
            () -> {
              if (busy) return;
              try {
                drafts();
                clips.remove(index);
                render();
              } catch (Exception e) {
                error(e);
              }
            });
      }
    } catch (Exception e) {
      error(e);
    }
  }

  void move(int index, int direction) {
    if (busy) return;
    try {
      drafts();
      int other = index + direction;
      if (other < 0 || other >= clips.length()) return;
      JSONObject a = clips.getJSONObject(index), b = clips.getJSONObject(other);
      clips.put(index, b);
      clips.put(other, a);
      render();
    } catch (Exception e) {
      error(e);
    }
  }

  void confirm(boolean overwrite) {
    if (busy) return;
    try {
      JSONArray values = ranges();
      long total = 0;
      for (int i = 0; i < values.length(); i++)
        total += values.getJSONObject(i).getLong("end") - values.getJSONObject(i).getLong("start");
      if (values.length() == 0 || total > AudioEngine.MAX_MILLIS)
        throw new IOException("请选择有效视频，输出最多60分钟");
      int width = Integer.parseInt(outputWidth.getText().toString()),
          height = Integer.parseInt(outputHeight.getText().toString());
      long target =
          Math.multiplyExact(Long.parseLong(targetMiB.getText().toString()), 1024L * 1024);
      boolean audio = sound.isChecked();
      VideoInfo.encoderFormat(width, height, 1000000);
      new AlertDialog.Builder(this)
          .setTitle(overwrite ? "覆盖首段素材全部副本？" : "另存编辑后的视频？")
          .setMessage(
              values.length()
                  + "段，按当前顺序；"
                  + seconds(total)
                  + "秒，"
                  + width
                  + " × "
                  + height
                  + "，MP4/30fps。"
                  + (audio ? "保留声音，AAC在模拟器测得约43毫秒起始延迟，实际手机未测。" : "本次输出无声。")
                  + (target > 0 ? "目标不超过" + targetMiB.getText() + "MiB，不能满足则不发布。" : "按画面尺寸自动选码率。")
                  + "\n"
                  + (overwrite
                      ? "同一ID/标签/全部组，含原相册；先备份所有原件，再请求正常系统写入许可。备份不自动删除；卸载/清数据会丢失，可从恢复 / 旧版导出。"
                      : "新ID，继承第一段的分组/标签；所有原件保持不变。")
                  + "输出不保留GPS/内嵌标题。准备与保存期间本库整理/传输暂缓。")
          .setNegativeButton("取消", null)
          .setPositiveButton(
              "准备保存", (d, w) -> prepare(values, overwrite, width, height, target, audio))
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  void prepare(
      JSONArray values, boolean overwrite, int width, int height, long target, boolean audio) {
    try {
      String id = values.getJSONObject(0).getString("id");
      boolean foreign =
          !getPackageName()
              .equals(edit.metadata(store.asset(id).getString("uri")).getString("owner"));
      for (JSONObject row : store.query("SELECT uri FROM copies WHERE asset=?", id))
        foreign |= !getPackageName().equals(edit.metadata(row.getString("uri")).getString("owner"));
      if (overwrite
          && foreign
          && checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
              != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        new AlertDialog.Builder(this)
            .setMessage("完整旧版备份需要系统媒体位置读取许可。不会上传位置；拒绝则保留原件，授权后请再次保存。")
            .setNegativeButton("取消", null)
            .setPositiveButton(
                "系统授权",
                (d, w) ->
                    requestPermissions(
                        new String[] {android.Manifest.permission.ACCESS_MEDIA_LOCATION}, 71))
            .show();
        return;
      }
    } catch (Exception e) {
      error(e);
      return;
    }
    background(
        () -> {
          JSONObject task = edit.prepare(values, overwrite, width, height, target, audio);
          taskId = task.getString("id");
          rollback = false;
          runOnUiThread(this::authorize);
        });
  }

  void crop(int index) {
    if (busy) return;
    try {
      drafts();
      JSONObject clip = clips.getJSONObject(index);
      background(
          () -> {
            android.graphics.Bitmap bitmap;
            JSONObject meta = edit.metadata(store.asset(clip.getString("id")).getString("uri"));
            try (android.content.res.AssetFileDescriptor fd =
                    edit.openDescriptor(edit.logicalUri(meta));
                android.media.MediaMetadataRetriever retriever =
                    new android.media.MediaMetadataRetriever()) {
              retriever.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
              int w = clip.getInt("displayWidth"), h = clip.getInt("displayHeight");
              double scale = Math.min(1, 640d / Math.max(w, h));
              bitmap =
                  retriever.getScaledFrameAtTime(
                      millis(clip.getString("startText")) * 1000,
                      android.media.MediaMetadataRetriever.OPTION_CLOSEST,
                      (int) Math.max(1, w * scale),
                      (int) Math.max(1, h * scale));
              if (bitmap == null) throw new IOException("系统不能生成此视频的裁剪预览");
              if (Math.abs((double) bitmap.getWidth() / bitmap.getHeight() - (double) w / h)
                  > 0.02) {
                bitmap.recycle();
                throw new IOException("系统预览方向/比例与视频标记不一致，未显示误导裁剪画面");
              }
            }
            runOnUiThread(
                () -> {
                  if (isDestroyed()) {
                    bitmap.recycle();
                    return;
                  }
                  cropPreview = bitmap;
                  showCrop(index);
                });
          });
    } catch (Exception e) {
      error(e);
    }
  }

  void showCrop(int index) {
    try {
      JSONObject clip = clips.getJSONObject(index);
      int w = clip.getInt("displayWidth"), h = clip.getInt("displayHeight");
      LinearLayout body = new LinearLayout(this);
      body.setOrientation(1);
      TextView help = new TextView(this);
      help.setText("拖动框选，或填写方向校正后的像素坐标。预览≤640px，输出按所选尺寸编码。");
      body.addView(help);
      VideoCropView view =
          new VideoCropView(
              w,
              h,
              new android.graphics.Rect(
                  clip.getInt("x"),
                  clip.getInt("y"),
                  clip.getInt("x") + clip.getInt("width"),
                  clip.getInt("y") + clip.getInt("height")));
      body.addView(
          view,
          new LinearLayout.LayoutParams(
              -1, (int) (220 * getResources().getDisplayMetrics().density)));
      TextView coordinateLabels = new TextView(this);
      coordinateLabels.setText("左 / 上 / 右 / 下（像素）");
      body.addView(coordinateLabels);
      LinearLayout coordinates = new LinearLayout(this);
      body.addView(coordinates);
      EditText[] values = new EditText[4];
      String[] labels = {"裁剪左", "裁剪上", "裁剪右", "裁剪下"};
      int[] initial = {view.rect.left, view.rect.top, view.rect.right, view.rect.bottom};
      for (int i = 0; i < 4; i++)
        values[i] = number(coordinates, labels[i], Integer.toString(initial[i]));
      view.changed =
          () -> {
            int[] v = {view.rect.left, view.rect.top, view.rect.right, view.rect.bottom};
            for (int i = 0; i < 4; i++) values[i].setText(Integer.toString(v[i]));
          };
      Runnable apply =
          () -> {
            android.graphics.Rect r =
                new android.graphics.Rect(
                    Integer.parseInt(values[0].getText().toString()),
                    Integer.parseInt(values[1].getText().toString()),
                    Integer.parseInt(values[2].getText().toString()),
                    Integer.parseInt(values[3].getText().toString()));
            if (r.left < 0
                || r.top < 0
                || r.right > w
                || r.bottom > h
                || r.width() < 2
                || r.height() < 2) throw new IllegalArgumentException("裁剪框超出画面或不足2像素");
            view.rect = r;
            view.invalidate();
          };
      button(
          body,
          "更新框选",
          () -> {
            try {
              apply.run();
            } catch (Exception e) {
              status.setText(TransferEngine.friendly(e));
            }
          });
      cropDialog =
          new AlertDialog.Builder(this)
              .setTitle("画面裁剪")
              .setView(body)
              .setNegativeButton("取消", null)
              .setPositiveButton("应用", null)
              .create();
      cropDialog.setOnDismissListener(
          d -> {
            view.setBackground(null);
            if (cropPreview != null) {
              cropPreview.recycle();
              cropPreview = null;
            }
            cropDialog = null;
          });
      cropDialog.setOnShowListener(
          d ->
              cropDialog
                  .getButton(AlertDialog.BUTTON_POSITIVE)
                  .setOnClickListener(
                      v -> {
                        try {
                          apply.run();
                          clip.put("x", view.rect.left)
                              .put("y", view.rect.top)
                              .put("width", view.rect.width())
                              .put("height", view.rect.height());
                          cropDialog.dismiss();
                          render();
                        } catch (Exception e) {
                          status.setText(TransferEngine.friendly(e));
                        }
                      }));
      cropDialog.show();
    } catch (Exception e) {
      if (cropPreview != null) {
        cropPreview.recycle();
        cropPreview = null;
      }
      error(e);
    }
  }

  final class VideoCropView extends android.view.View {
    final int width, height;
    android.graphics.Rect rect;
    final android.graphics.RectF display = new android.graphics.RectF();
    final android.graphics.Paint paint = new android.graphics.Paint(3);
    float startX, startY;
    Runnable changed = () -> {};

    VideoCropView(int width, int height, android.graphics.Rect rect) {
      super(VideoEditActivity.this);
      this.width = width;
      this.height = height;
      this.rect = rect;
      setContentDescription("视频裁剪框，拖动框选区域");
    }

    @Override
    protected void onDraw(android.graphics.Canvas canvas) {
      if (cropPreview == null || cropPreview.isRecycled()) return;
      float scale = Math.min(getWidth() / (float) width, getHeight() / (float) height),
          w = width * scale,
          h = height * scale;
      display.set(
          (getWidth() - w) / 2, (getHeight() - h) / 2, (getWidth() + w) / 2, (getHeight() + h) / 2);
      paint.setStyle(android.graphics.Paint.Style.FILL);
      canvas.drawBitmap(cropPreview, null, display, paint);
      paint.setColor(android.graphics.Color.YELLOW);
      paint.setStyle(android.graphics.Paint.Style.STROKE);
      paint.setStrokeWidth(3);
      canvas.drawRect(
          display.left + rect.left * scale,
          display.top + rect.top * scale,
          display.left + rect.right * scale,
          display.top + rect.bottom * scale,
          paint);
    }

    @Override
    public boolean onTouchEvent(android.view.MotionEvent event) {
      if (cropPreview == null || display.width() == 0) return false;
      float
          x = Math.max(0, Math.min(width, (event.getX() - display.left) * width / display.width())),
          y =
              Math.max(
                  0, Math.min(height, (event.getY() - display.top) * height / display.height()));
      if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
        startX = x;
        startY = y;
        return true;
      }
      if (event.getAction() == android.view.MotionEvent.ACTION_MOVE
          || event.getAction() == android.view.MotionEvent.ACTION_UP) {
        rect.set(
            (int) Math.min(x, startX),
            (int) Math.min(y, startY),
            Math.min(width, Math.max((int) x, (int) startX) + 1),
            Math.min(height, Math.max((int) y, (int) startY) + 1));
        changed.run();
        invalidate();
        return true;
      }
      return true;
    }
  }

  interface Work {
    void run() throws Exception;
  }

  void background(Work work) {
    if (busy) return;
    busy = true;
    long ticket = ++workEpoch;
    worker.execute(
        () -> {
          activeThread = Thread.currentThread();
          try {
            work.run();
          } catch (Exception e) {
            runOnUiThread(() -> error(e));
          } finally {
            activeThread = null;
            runOnUiThread(
                () -> {
                  if (workEpoch == ticket) busy = false;
                });
          }
        });
  }

  void error(Exception e) {
    if (isDestroyed()) return;
    status.setText(TransferEngine.friendly(e));
    new AlertDialog.Builder(this)
        .setTitle("视频编辑未完成")
        .setMessage(TransferEngine.friendly(e) + "\n原件/恢复记录保留，可从恢复 / 旧版继续或在未写入时取消。")
        .setPositiveButton("知道了", null)
        .show();
  }

  void authorize() {
    if (isDestroyed()) return;
    try {
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0),
          p = new JSONObject(task.getString("payload"));
      List<Uri> uris = edit.permissionUris(p);
      if (!uris.isEmpty())
        startIntentSenderForResult(
            MediaStore.createWriteRequest(getContentResolver(), uris).getIntentSender(),
            92,
            null,
            0,
            0,
            0);
      else execute();
    } catch (Exception e) {
      error(e);
    }
  }

  void execute() {
    busy = false;
    background(
        () -> {
          JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0);
          edit.run(task, rollback);
          JSONObject p =
              new JSONObject(
                  store
                      .query("SELECT payload FROM tasks WHERE id=?", taskId)
                      .get(0)
                      .getString("payload"));
          resultId = p.optString("new_id", task.getString("asset"));
          sendBroadcast(new Intent("dev.pimg.android.REFRESH").setPackage(getPackageName()));
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                status.setText(
                    rollback ? "完整旧版已恢复，ID/组/标签保留" : "视频保存完成，全部副本已核验；可播放结果。可在图库刷新后重新编辑。");
                new AlertDialog.Builder(this)
                    .setMessage(status.getText())
                    .setPositiveButton("完成", null)
                    .show();
              });
        });
  }

  void history(int offset) {
    if (busy) return;
    try {
      List<JSONObject> tasks =
          store.query(
              "SELECT id,state,error,json_extract(payload,'$.asset_snapshot.name') AS"
                  + " name,json_extract(payload,'$.phase') AS phase FROM tasks WHERE"
                  + " type='video_edit' ORDER BY updated DESC LIMIT 72 OFFSET ?",
              Integer.toString(offset));
      String[] labels = new String[tasks.size()];
      for (int i = 0; i < labels.length; i++) {
        JSONObject t = tasks.get(i);
        labels[i] =
            t.optString("name")
                + " · "
                + (t.optString("state").equals("done") ? "已结束/旧版" : "待恢复")
                + " · "
                + t.optString("error");
      }
      AlertDialog.Builder dialog =
          new AlertDialog.Builder(this)
              .setTitle("视频记录与旧版")
              .setItems(
                  labels,
                  (d, n) -> {
                    taskId = tasks.get(n).optString("id");
                    new AlertDialog.Builder(this)
                        .setItems(
                            new String[] {"继续保存", "恢复完整旧版", "取消未写入任务", "导出原始备份"},
                            (a, k) -> {
                              if (k == 3) {
                                exportBackup();
                                return;
                              }
                              if (k == 2) {
                                background(
                                    () -> {
                                      edit.cancel(taskId);
                                      runOnUiThread(() -> status.setText("已取消未写入任务；原件和备份保留"));
                                    });
                                return;
                              }
                              rollback = k == 1;
                              authorize();
                            })
                        .show();
                  })
              .setNegativeButton("关闭", null);
      if (tasks.size() == 72) dialog.setNeutralButton("更早记录", (d, w) -> history(offset + 72));
      if (offset > 0) dialog.setPositiveButton("较新记录", (d, w) -> history(Math.max(0, offset - 72)));
      dialog.show();
    } catch (Exception e) {
      error(e);
    }
  }

  void exportBackup() {
    try {
      JSONObject p =
          new JSONObject(
              store
                  .query("SELECT payload FROM tasks WHERE id=?", taskId)
                  .get(0)
                  .getString("payload"));
      if (!p.has("raw_hash")) throw new IOException("备份尚未完成");
      startActivityForResult(
          new Intent(Intent.ACTION_CREATE_DOCUMENT)
              .addCategory(Intent.CATEGORY_OPENABLE)
              .setType(p.getJSONObject("asset_snapshot").getString("mime"))
              .putExtra(
                  Intent.EXTRA_TITLE,
                  "original-" + p.getJSONObject("asset_snapshot").getString("name")),
          94);
    } catch (Exception e) {
      error(e);
    }
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == 92) {
      if (result == RESULT_OK) execute();
      else status.setText("系统写入许可被拒绝，未覆盖原件；准备记录保留，可继续或安全取消。");
    }
    if (request == 94 && result == RESULT_OK && data != null) {
      Uri target = data.getData();
      background(
          () -> {
            JSONObject p =
                new JSONObject(
                    store
                        .query("SELECT payload FROM tasks WHERE id=?", taskId)
                        .get(0)
                        .getString("payload"));
            File file = new File(edit.directory(taskId), "original");
            if (!edit.fileHash(file).equals(p.getString("raw_hash")))
              throw new IOException("旧版校验失败，未导出");
            try (InputStream in = new FileInputStream(file);
                OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
              if (out == null) throw new IOException("文档不可写");
              ImageCrop.transfer(in, out);
            }
            try (InputStream in = getContentResolver().openInputStream(target)) {
              if (in == null || !Core.hash(in).sha256().equals(p.getString("raw_hash")))
                throw new IOException("导出读回SHA失败，原备份保留");
            }
            runOnUiThread(() -> status.setText("完整原始视频备份已导出并通过SHA校验"));
          });
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle b) {
    super.onSaveInstanceState(b);
    try {
      drafts();
    } catch (Exception ignored) {
    }
    b.putString("clips", clips.toString());
    b.putString("task", taskId);
    b.putString("result", resultId);
    b.putBoolean("rollback", rollback);
    b.putString("width", outputWidth.getText().toString());
    b.putString("height", outputHeight.getText().toString());
    b.putString("target", targetMiB.getText().toString());
    b.putBoolean("sound", sound.isChecked());
  }

  @Override
  protected void onDestroy() {
    if (cropDialog != null) cropDialog.dismiss();
    Thread active = activeThread;
    if (active != null) active.interrupt();
    worker.execute(store::close);
    worker.shutdown();
    super.onDestroy();
  }
}
