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
public final class AudioEditActivity extends Activity {
  Store store;
  AudioEdit edit;
  TextView status;
  Spinner outputFormat;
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
    edit = new AudioEdit(this, store);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(1);
    root.setPadding(16, 12, 16, 12);
    setContentView(root);
    status = new TextView(this);
    status.setText("按顺序截取与拼接。首段决定覆盖目标与继承来源。");
    root.addView(status);
    LinearLayout formats = new LinearLayout(this);
    root.addView(formats);
    outputFormat = new Spinner(this);
    outputFormat.setAdapter(
        new ArrayAdapter<>(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            new String[] {"另存 WAV · 无损PCM", "另存 M4A · 较小体积", "另存 MP3 · 通用有损", "另存 FLAC · 无损压缩"}));
    outputFormat.setContentDescription("另存音频格式");
    formats.addView(outputFormat, new LinearLayout.LayoutParams(0, -2, 2));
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
      outputFormat.setSelection(saved.getInt("outputFormat", 0));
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
            throw new IOException("先在本机选择1–16份音频，可在这里调整顺序和复制片段");
          JSONArray next = new JSONArray();
          for (String id : ids) {
            store.requireActive(id);
            JSONObject asset = store.asset(id);
            if (!asset.getString("mime").startsWith("audio/"))
              throw new IOException("所选包含非音频，请重新选择");
            AudioEngine.Info info = AudioEngine.inspect(this, Uri.parse(asset.getString("uri")));
            next.put(
                new JSONObject()
                    .put("id", id)
                    .put("name", asset.getString("name"))
                    .put("startText", "0.000")
                    .put("endText", seconds(info.durationMs()))
                    .put("duration", info.durationMs())
                    .put("rate", info.rate())
                    .put("channels", info.channels()));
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

  void limits() {
    new AlertDialog.Builder(this)
        .setTitle("格式与限制")
        .setMessage(
            "WAV：48kHz双声道PCM16；M4A：48kHz双声道AAC-LC约192kbps，有损压缩，包含编码前后填充，当前API34模拟器中原内容约后移43毫秒，实际手机未测，总额外时长最多100毫秒；需要精确范围请选WAV。MP3：48kHz双声道192kbps，有损且可能有编码延迟/填充，最多100毫秒；FLAC：无损保存编辑后的48kHz双声道PCM16，源格式不同时会重采样。覆盖按首段原格式，支持WAV、AAC音轨的M4A、MP3和FLAC。\n"
                + "输入8–48kHz单/双声道，以实际系统解码为准；混合采样率线性转换，单声道复制为双声道。最多16段，输出60分钟，不同来源快照总计2GiB。内部标题/封面不保留，应用分组/标签继承首段。\n"
                + "旧版备份不自动删除；卸载/清数据会丢失，请按需在恢复 / 旧版导出。长按音轨名称查看实际文件名和来源格式。")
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
      result.put(new JSONObject().put("id", c.getString("id")).put("start", start).put("end", end));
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
                  .setTitle("音轨详情")
                  .setMessage(
                      c.optString("name")
                          + "\n"
                          + c.optInt("rate")
                          + "Hz / "
                          + c.optInt("channels")
                          + "声道")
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
        throw new IOException("请选择有效片段，输出最多60分钟");
      String format =
          overwrite
              ? AudioEdit.overwriteFormat(store.asset(values.getJSONObject(0).getString("id")))
              : new String[] {"wav", "m4a", "mp3", "flac"}[outputFormat.getSelectedItemPosition()];
      AudioFileEncoding.available(format);
      new AlertDialog.Builder(this)
          .setTitle(overwrite ? "覆盖首段素材全部副本？" : "另存拼接音频？")
          .setMessage(
              values.length()
                  + "段，顺序以当前列表为准；输出"
                  + seconds(total)
                  + "秒，" + format.toUpperCase(Locale.ROOT)
                  + (format.equals("mp3") || format.equals("m4a")
                      ? "有损压缩，编码延迟/填充可能影响边界（最多100毫秒），精确范围选WAV/FLAC。约"
                      : "48kHz双声道PCM16，FLAC无损保存编辑后的PCM（源音频可能重采样）。最多约")
                  + android.text.format.Formatter.formatFileSize(
                      this, format.equals("m4a") || format.equals("mp3") ? total * 24 + 4096 : total * 200 + 1024 * 1024)
                  + "/副本。"
                  + (overwrite
                      ? "同一ID/标签/全部组，含原相册；先留完整旧版备份，再请求系统写入许可。"
                      : "新ID，继承第一段素材的组/标签；其他输入不变。")
                  + (overwrite ? "\n备份不自动删除；卸载/清数据会丢失私有备份，可在旧版中导出。" : "\n")
                  + "输出不保留内嵌标签/封面，未完成前本库整理/传输暂停。")
          .setNegativeButton("取消", null)
          .setPositiveButton(
              "准备保存",
              (d, w) ->
                  background(
                      () -> {
                        JSONObject task = edit.prepare(values, overwrite, format);
                        taskId = task.getString("id");
                        rollback = false;
                        runOnUiThread(this::authorize);
                      }))
          .show();
    } catch (Exception e) {
      error(e);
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
        .setTitle("音频编辑未完成")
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
                    rollback ? "完整旧版已恢复，ID/组/标签保留" : "音频保存完成，全部副本已核验；可播放结果。旧版备份仍保留。可在图库刷新后重新编辑。");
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
                  + " type='audio_edit' ORDER BY updated DESC LIMIT 72 OFFSET ?",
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
              .setTitle("音频记录与旧版")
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
            runOnUiThread(() -> status.setText("完整原始音频备份已导出并通过SHA校验"));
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
    b.putInt("outputFormat", outputFormat.getSelectedItemPosition());
  }

  @Override
  protected void onDestroy() {
    Thread active = activeThread;
    if (active != null) active.interrupt();
    worker.execute(store::close);
    worker.shutdown();
    super.onDestroy();
  }
}
