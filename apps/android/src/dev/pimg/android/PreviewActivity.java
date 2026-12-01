package dev.pimg.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.WindowInsetsController;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import org.json.JSONObject;

/** Private viewer entry; receives logical asset IDs, never arbitrary network URLs. */
public final class PreviewActivity extends Activity implements PreviewController.Listener {
  private PreviewController controller;
  private Store store;
  private Cursor ids;
  private boolean gallery, focused;
  private String filingGroup;
  private LinearLayout header, playerBar, errorBar, albums;
  private HorizontalScrollView albumRail;
  private TextView counter;
  private ImageButton previous, next;
  private int index, position;
  private boolean playOnStart = true, active, dragging, receiverRegistered, recreationPlaying;
  private ImageView image;
  private VideoSurface video;
  private TextView title, detail, time, audioLabel;
  private SeekBar seek;
  private Button play, system;
  private Uri source;
  private String mime = "";
  private final BroadcastReceiver updatesReceiver =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
          if ("dev.pimg.android.REFRESH".equals(intent.getAction())) {
            if (active && gallery && !isFinishing()) {
              checkFiling();
              renderAlbums();
            }
          } else if (controller != null) controller.pause();
        }
      };

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    store = new Store(this);
    gallery = getIntent().getBooleanExtra("gallery", false);
    if (gallery) ids = libraryIds();
    else {
      // Audio/video editor previews supply a short, explicit playlist.
      ArrayList<String> input = getIntent().getStringArrayListExtra("ids");
      ArrayList<String> list = input != null && input.size() <= 72 ? new ArrayList<>(input) : new ArrayList<>();
      String first = getIntent().getStringExtra("id");
      if (first != null && !list.contains(first)) list.add(0, first);
      MatrixCursor playlist = new MatrixCursor(new String[] {"id"}, list.size());
      for (String id : list) playlist.addRow(new Object[] {id});
      ids = playlist;
    }
    if (ids.getCount() == 0) {
      if (gallery) Toast.makeText(this, "当前范围没有可整理的照片", Toast.LENGTH_SHORT).show();
      finish();
      return;
    }
    int requested = state == null ? getIntent().getIntExtra("index", 0) : state.getInt("index");
    index = Math.max(0, Math.min(ids.getCount() - 1, requested));
    String first = state == null ? getIntent().getStringExtra("id") : state.getString("asset");
    if (first != null && !first.equals(currentId())) {
      ids.moveToPosition(-1);
      while (ids.moveToNext()) {
        if (first.equals(ids.getString(0))) {
          index = ids.getPosition();
          break;
        }
      }
    }
    if (state != null) {
      position = state.getInt("position");
      playOnStart = state.getBoolean("playing", false);
      focused = state.getBoolean("focused");
      if (currentId().equals(first)) filingGroup = state.getString("filingGroup");
    }
    controller = new PreviewController(this, this);
    build();
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  private Cursor libraryIds() {
    return store.viewerIds(getIntent().getStringExtra("group"), getIntent().getStringExtra("search"),
        getIntent().getBooleanExtra("photos", false));
  }

  private String currentId() {
    ids.moveToPosition(index);
    return ids.getString(0);
  }

  private void build() {
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(GalleryUi.DARK);
    getWindow().setDecorFitsSystemWindows(false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    setContentView(root);
    root.setOnApplyWindowInsetsListener((view, insets) -> {
      Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
      view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
      return insets;
    });
    header = new LinearLayout(this);
    header.setGravity(Gravity.CENTER_VERTICAL);
    root.addView(header);
    GalleryUi.icon(header, gallery ? R.drawable.ic_gallery : R.drawable.ic_back,
        gallery ? "返回图库" : "返回", GalleryUi.LIGHT).setOnClickListener(v -> finish());
    LinearLayout labels = new LinearLayout(this);
    labels.setOrientation(LinearLayout.VERTICAL);
    labels.setPadding(dp(4), dp(3), 0, dp(3));
    header.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
    title = new TextView(this);
    title.setTextSize(15);
    title.setTextColor(GalleryUi.LIGHT);
    title.setSingleLine();
    title.setEllipsize(TextUtils.TruncateAt.END);
    labels.addView(title);
    counter = new TextView(this);
    counter.setTextSize(12);
    counter.setTextColor(GalleryUi.MINT);
    labels.addView(counter);
    previous = GalleryUi.icon(header, R.drawable.ic_back, "上一项", GalleryUi.LIGHT);
    previous.setOnClickListener(v -> move(-1));
    next = GalleryUi.icon(header, R.drawable.ic_forward, "下一项", GalleryUi.LIGHT);
    next.setOnClickListener(v -> move(1));
    GalleryUi.icon(header, R.drawable.ic_more, "素材操作", GalleryUi.LIGHT)
        .setOnClickListener(this::options);
    FrameLayout frame = new FrameLayout(this);
    frame.setBackgroundColor(Color.BLACK);
    root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));
    image = new ImageView(this);
    image.setScaleType(ImageView.ScaleType.FIT_CENTER);
    image.setFocusable(true);
    image.setOnClickListener(v -> {
      focused = !focused;
      showChrome();
    });
    image.setOnTouchListener(new PhotoTouch());
    frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
    audioLabel = new TextView(this);
    audioLabel.setText("音频");
    audioLabel.setTextColor(Color.rgb(161, 210, 212));
    audioLabel.setTextSize(40);
    audioLabel.setGravity(Gravity.CENTER);
    audioLabel.setVisibility(View.GONE);
    frame.addView(audioLabel, new FrameLayout.LayoutParams(-1, -1));
    video = new VideoSurface(this);
    video.setContentDescription("视频播放画面");
    video.setVisibility(View.GONE);
    FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER);
    frame.addView(video, params);
    video
        .getHolder()
        .addCallback(
            new SurfaceHolder.Callback() {
              public void surfaceCreated(SurfaceHolder holder) {
                if (active) controller.surface(holder.getSurface());
              }

              public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (active) controller.surface(holder.getSurface());
              }

              public void surfaceDestroyed(SurfaceHolder holder) {
                if (controller != null) controller.surface(null);
              }
            });
    detail = new TextView(this);
    detail.setTextSize(14);
    detail.setGravity(Gravity.CENTER);
    detail.setTextColor(GalleryUi.LIGHT);
    detail.setPadding(dp(18), dp(8), dp(18), dp(8));
    frame.addView(detail, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
    playerBar = new LinearLayout(this);
    playerBar.setGravity(Gravity.CENTER_VERTICAL);
    root.addView(playerBar);
    play = button(playerBar, "播放", () -> controller.toggle());
    time = new TextView(this);
    time.setTextColor(Color.WHITE);
    time.setTextSize(13);
    playerBar.addView(time);
    seek = new SeekBar(this);
    seek.setContentDescription("播放进度");
    playerBar.addView(seek, new LinearLayout.LayoutParams(0, dp(48), 1));
    seek.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          public void onProgressChanged(SeekBar bar, int value, boolean user) {
            if (user) time.setText(clock(value) + " / " + clock(bar.getMax()));
          }

          public void onStartTrackingTouch(SeekBar bar) {
            dragging = true;
          }

          public void onStopTrackingTouch(SeekBar bar) {
            dragging = false;
            controller.seek(bar.getProgress());
          }
        });
    errorBar = new LinearLayout(this);
    errorBar.setGravity(Gravity.CENTER);
    root.addView(errorBar);
    button(errorBar, "重新读取", this::retry);
    system = button(errorBar, "用系统应用打开", this::openSystem);
    albumRail = new HorizontalScrollView(this);
    albumRail.setHorizontalScrollBarEnabled(false);
    albums = new LinearLayout(this);
    albums.setGravity(Gravity.CENTER_VERTICAL);
    albums.setPadding(dp(8), dp(4), dp(4), dp(4));
    albumRail.addView(albums);
    root.addView(albumRail);
    showChrome();
  }

  private Button button(LinearLayout parent, String label, Runnable action) {
    Button button = GalleryUi.textButton(this, label, GalleryUi.LIGHT, action);
    parent.addView(button);
    return button;
  }

  private void showChrome() {
    header.setVisibility(focused ? View.GONE : View.VISIBLE);
    albumRail.setVisibility(gallery && !focused ? View.VISIBLE : View.GONE);
    image.setContentDescription(focused ? "显示整理工具" : "隐藏整理工具");
    WindowInsetsController bars = getWindow().getInsetsController();
    if (bars == null) return;
    bars.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    if (focused) bars.hide(WindowInsets.Type.systemBars());
    else bars.show(WindowInsets.Type.systemBars());
  }

  private final class PhotoTouch implements View.OnTouchListener {
    private float x, y;
    private boolean moved, multiple;
    private final int slop = ViewConfiguration.get(PreviewActivity.this).getScaledTouchSlop();

    @Override public boolean onTouch(View view, MotionEvent event) {
      float dx = event.getX() - x, dy = event.getY() - y;
      switch (event.getActionMasked()) {
        case MotionEvent.ACTION_DOWN:
          x = event.getX(); y = event.getY();
          moved = multiple = false;
          return true;
        case MotionEvent.ACTION_POINTER_DOWN:
          multiple = true;
          return true;
        case MotionEvent.ACTION_MOVE:
          if (Math.max(Math.abs(dx), Math.abs(dy)) > slop) moved = true;
          return true;
        case MotionEvent.ACTION_UP:
          if (multiple) return true;
          if (Math.abs(dx) >= dp(44) && Math.abs(dx) > 1.3f * Math.abs(dy)) move(dx < 0 ? 1 : -1);
          else if (gallery && !focused && dy < -dp(80) && -dy > 1.5f * Math.abs(dx)) trash();
          else if (!moved && Math.max(Math.abs(dx), Math.abs(dy)) <= slop) view.performClick();
          return true;
        default:
          return true;
      }
    }
  }

  private void retry() {
    position = 0;
    playOnStart = false;
    load();
  }

  private void options(View anchor) {
    PopupMenu menu = new PopupMenu(this, anchor);
    if (gallery) {
      menu.getMenu().add("标签与分组").setOnMenuItemClickListener(i -> {
        setResult(RESULT_OK, new Intent().putExtra("detail", currentId()));
        finish();
        return true;
      });
      if (mime.startsWith("image/")) menu.getMenu().add("图片裁剪").setOnMenuItemClickListener(i -> {
        startActivity(new Intent(this, CropActivity.class).putExtra("id", currentId()));
        return true;
      });
      menu.getMenu().add("移到回收站").setOnMenuItemClickListener(i -> { trash(); return true; });
    }
    menu.getMenu().add("文件信息").setOnMenuItemClickListener(i -> {
      try {
        JSONObject asset = store.asset(currentId());
        String info = mime + "　" + android.text.format.Formatter.formatFileSize(this, asset.getLong("size"));
        if (mime.startsWith("image/")) info += "\n" + controller.snapshot().message();
        new AlertDialog.Builder(this).setTitle(asset.getString("name")).setMessage(info)
            .setPositiveButton("关闭", null).show();
      } catch (Exception e) { Toast.makeText(this, TransferService.friendly(e), Toast.LENGTH_LONG).show(); }
      return true;
    });
    menu.getMenu().add("重新读取").setOnMenuItemClickListener(i -> { retry(); return true; });
    menu.getMenu().add("用系统应用打开").setEnabled(source != null)
        .setOnMenuItemClickListener(i -> { openSystem(); return true; });
    menu.show();
  }

  private void trash() {
    startActivityForResult(new Intent(this, TrashActivity.class).putExtra("returnToViewer", true)
        .putStringArrayListExtra("ids", new ArrayList<>(List.of(currentId()))), 1);
  }

  @Override protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request != 1 || !gallery) return;
    try {
      if (store.asset(currentId()).getInt("trashed") == 0) return;
      ids.close();
      ids = libraryIds();
      if (ids.getCount() == 0) { finish(); return; }
      index = Math.min(index, ids.getCount() - 1);
      position = 0;
      load();
    } catch (Exception error) {
      Toast.makeText(this, TransferService.friendly(error), Toast.LENGTH_LONG).show();
      finish();
    }
  }

  private void renderAlbums() {
    if (!gallery) return;
    String id = currentId();
    albums.removeAllViews();
    if (filingGroup != null) {
      TextView progress = new TextView(this);
      progress.setGravity(Gravity.CENTER_VERTICAL);
      progress.setMinHeight(dp(48));
      progress.setPadding(dp(8), 0, dp(8), 0);
      progress.setTextColor(GalleryUi.MINT);
      progress.setText("正在加入「" + filingGroup + "」…");
      progress.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
      albums.addView(progress);
      return;
    }
    albumButton("＋ 新分组", "新建分组", false, () -> newGroup(id));
    try {
      List<String> member = store.groups(id);
      List<JSONObject> choices = store.query(
          "SELECT g.name FROM groups_table g LEFT JOIN album_map a ON a.group_name=g.name"
              + " WHERE g.name!='' ORDER BY a.source IS NOT NULL,g.name LIMIT 9");
      for (int i = 0; i < Math.min(8, choices.size()); i++) {
        String name = choices.get(i).getString("name");
        boolean joined = member.contains(name);
        albumButton((joined ? "✓ " : "") + name, (joined ? "已在分组 " : "加入分组 ") + name,
            joined, () -> fileIn(id, name, true));
      }
      if (choices.size() > 8) albumButton("全部分组…", "选择其他分组", false, () -> allGroups(id));
    } catch (Exception error) {
      Toast.makeText(this, TransferService.friendly(error), Toast.LENGTH_LONG).show();
    }
  }

  private void albumButton(String label, String description, boolean joined, Runnable action) {
    Button chip = GalleryUi.textButton(this, label, joined ? GalleryUi.INK : GalleryUi.LIGHT, action);
    GalleryUi.chip(chip, joined ? GalleryUi.MINT : 0xff2c3936, 12);
    chip.setMaxWidth(dp(180));
    chip.setContentDescription(description);
    chip.setEnabled(!joined);
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
    params.setMargins(0, 0, dp(6), 0);
    albums.addView(chip, params);
  }

  private void allGroups(String id) {
    try {
      String[] names = store.query("SELECT name FROM groups_table WHERE name!='' ORDER BY name")
          .stream().map(g -> g.optString("name")).toArray(String[]::new);
      new AlertDialog.Builder(this).setTitle("加入分组").setItems(names,
          (dialog, which) -> fileIn(id, names[which], true)).setNegativeButton("取消", null).show();
    } catch (Exception error) {
      Toast.makeText(this, TransferService.friendly(error), Toast.LENGTH_LONG).show();
    }
  }

  private void newGroup(String id) {
    EditText input = new EditText(this);
    input.setHint("分组名称");
    input.setSingleLine();
    FrameLayout field = new FrameLayout(this);
    field.setPadding(dp(20), dp(6), dp(20), 0);
    field.addView(input);
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("新建分组")
        .setMessage("在分组目录保存一份文件，并保留原有分组和标签。").setView(field)
        .setNegativeButton("取消", null).setPositiveButton("加入分组", null).create();
    dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
      try {
        String name = Core.groupName(input.getText().toString());
        if (fileIn(id, name, false)) dialog.dismiss();
      } catch (IllegalArgumentException error) {
        input.setError(error.getMessage());
      }
    }));
    dialog.show();
  }

  private boolean fileIn(String id, String name, boolean existing) {
    if (filingGroup != null || !id.equals(currentId())) return false;
    try {
      if (store.groups(id).contains(name)) {
        Toast.makeText(this, "素材已在此分组", Toast.LENGTH_SHORT).show();
        return true;
      }
      store.enqueueCopies(List.of(id), name, existing);
      TransferService.scheduleLocal(this);
      filingGroup = name;
      checkFiling();
      renderAlbums();
      return true;
    } catch (Exception error) {
      Toast.makeText(this, TransferService.friendly(error), Toast.LENGTH_LONG).show();
      return false;
    }
  }

  private void checkFiling() {
    if (filingGroup == null) return;
    String name = filingGroup;
    try {
      List<JSONObject> tasks = store.query(
          "SELECT state,error FROM tasks WHERE type='copy' AND asset=? AND json_extract(payload,'$.group')=?"
              + " ORDER BY rowid DESC LIMIT 1", currentId(), name);
      if (tasks.isEmpty()) throw new IllegalStateException("复制记录已变化，请重新选择分组");
      JSONObject task = tasks.get(0);
      String state = task.getString("state");
      if (state.equals("queued") || state.equals("running")) return;
      filingGroup = null;
      if (state.equals("done") && task.optString("error").isEmpty()) {
        Toast.makeText(this, "已加入「" + name + "」", Toast.LENGTH_SHORT).show();
        move(1);
      } else {
        String reason = task.optString("error");
        new AlertDialog.Builder(this).setTitle("未能加入「" + name + "」")
            .setMessage((reason.isEmpty() ? "复制任务已暂停" : reason) + "。可在图库的传输队列中重试。")
            .setPositiveButton("知道了", null).show();
      }
    } catch (Exception e) {
      filingGroup = null;
      Toast.makeText(this, TransferService.friendly(e), Toast.LENGTH_LONG).show();
    }
  }

  private static String clock(int milliseconds) {
    int seconds = Math.max(0, milliseconds / 1000);
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
  }

  @Override
  protected void onStart() {
    super.onStart();
    if (controller == null) return;
    active = true;
    IntentFilter updates = new IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY);
    if (gallery) updates.addAction("dev.pimg.android.REFRESH");
    registerReceiver(updatesReceiver, updates, Context.RECEIVER_NOT_EXPORTED);
    receiverRegistered = true;
    load();
    if (filingGroup != null) {
      checkFiling();
      renderAlbums();
    }
  }

  private void load() {
    if (!active || isFinishing()) return;
    clearView();
    previous.setEnabled(index > 0);
    next.setEnabled(index + 1 < ids.getCount());
    title.setText(gallery ? "整理素材" : "本地查看");
    counter.setText((index + 1) + " / " + ids.getCount());
    renderAlbums();
    detail.setText("正在读取…");
    controller.load(currentId(), position, playOnStart);
  }

  private void move(int direction) {
    int target = index + direction;
    if (target < 0 || target >= ids.getCount()) return;
    filingGroup = null;
    index = target;
    position = 0;
    playOnStart = true;
    load();
  }

  @Override
  public void source(String name, String type, Uri uri) {
    if (!active) return;
    title.setText(name);
    source = uri;
    mime = type;
    system.setEnabled(true);
    boolean audiovisual = type.startsWith("audio/") || type.startsWith("video/");
    video.setVisibility(type.startsWith("video/") ? View.VISIBLE : View.GONE);
    audioLabel.setVisibility(type.startsWith("audio/") ? View.VISIBLE : View.GONE);
    image.setVisibility(type.startsWith("image/") ? View.VISIBLE : View.GONE);
    playerBar.setVisibility(audiovisual ? View.VISIBLE : View.GONE);
    if (focused && !type.startsWith("image/")) {
      focused = false;
      showChrome();
    }
  }

  @Override
  public void image(android.graphics.drawable.Drawable drawable, String description) {
    if (!active) {
      PreviewController.disposeImage(drawable);
      return;
    }
    image.setImageDrawable(drawable);
    detail.setVisibility(View.GONE);
  }

  @Override
  public void state(PreviewController.Snapshot state) {
    if (!active) return;
    boolean error = state.phase().equals("error");
    boolean notice = error || state.phase().equals("loading")
        || (!state.message().isEmpty() && !state.phase().equals("image") && !state.playing());
    detail.setText(state.message());
    detail.setVisibility(notice ? View.VISIBLE : View.GONE);
    errorBar.setVisibility(error ? View.VISIBLE : View.GONE);
    if (error && focused) { focused = false; showChrome(); }
    boolean ready = state.phase().equals("ready") || state.phase().equals("ended");
    if (ready || state.phase().equals("image")) albums.setVisibility(View.VISIBLE);
    play.setEnabled(ready);
    seek.setEnabled(ready);
    play.setText(state.playing() ? "暂停" : state.phase().equals("ended") ? "重播" : "播放");
    if (!dragging) {
      seek.setMax(Math.max(1, state.duration()));
      seek.setProgress(state.position());
      time.setText(clock(state.position()) + " / " + clock(state.duration()));
    }
    if (state.width() > 0 && state.height() > 0 && mime.startsWith("video/"))
      video.aspect(state.width(), state.height());
    if (state.playing()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }

  private void openSystem() {
    if (source == null) return;
    try {
      startActivity(
          new Intent(Intent.ACTION_VIEW)
              .setDataAndType(source, mime)
              .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    } catch (Exception e) {
      detail.setText("没有可用的系统查看器或当前媒体权限不足，请返回图库核对");
      Toast.makeText(this, detail.getText(), Toast.LENGTH_LONG).show();
    }
  }

  private void clearView() {
    image.setImageDrawable(null);
    albums.setVisibility(View.INVISIBLE);
    image.setVisibility(View.GONE);
    playerBar.setVisibility(View.GONE);
    errorBar.setVisibility(View.GONE);
    detail.setVisibility(View.VISIBLE);
    source = null;
    mime = "";
    video.setVisibility(View.GONE);
    audioLabel.setVisibility(View.GONE);
    seek.setEnabled(false);
    play.setEnabled(false);
    system.setEnabled(false);
    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    if (controller != null && ids.getCount() > 0) {
      state.putString("asset", currentId());
      state.putBoolean("focused", focused);
      state.putString("filingGroup", filingGroup);
      PreviewController.Snapshot current = controller.snapshot();
      state.putInt("position", active ? current.position() : position);
      state.putBoolean("playing", active ? current.playing() : recreationPlaying);
      state.putInt("index", index);
    }
    super.onSaveInstanceState(state);
  }

  @Override
  protected void onStop() {
    active = false;
    if (controller != null) {
      PreviewController.Snapshot current = controller.snapshot();
      position = current.position();
      recreationPlaying = current.playing();
      playOnStart = false;
      controller.suspend();
      clearView();
    }
    if (receiverRegistered) {
      unregisterReceiver(updatesReceiver);
      receiverRegistered = false;
    }
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    if (controller != null) controller.close();
    if (ids != null) ids.close();
    if (store != null) store.close();
    super.onDestroy();
  }

  private static final class VideoSurface extends SurfaceView {
    private int width, height;

    VideoSurface(Context context) {
      super(context);
    }

    void aspect(int width, int height) {
      if (this.width != width || this.height != height) {
        this.width = width;
        this.height = height;
        requestLayout();
      }
    }

    @Override
    protected void onMeasure(int w, int h) {
      int availableW = MeasureSpec.getSize(w), availableH = MeasureSpec.getSize(h);
      if (width > 0 && height > 0 && availableW > 0 && availableH > 0) {
        double scale = Math.min((double) availableW / width, (double) availableH / height);
        setMeasuredDimension(
            Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale)));
      } else super.onMeasure(w, h);
    }
  }
}
