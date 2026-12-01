package dev.pimg.android;

import android.Manifest;
import android.app.*;
import android.app.job.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.security.cert.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends Activity {
  private Store store;
  private Media media;
  private LinearLayout root, toolbar, detailPanel, page, filters, emptyPanel, tabs;
  private Button pageBack, pageNext, emptyAction, localTab, remoteTab;
  private boolean selecting, hasNext, openPhotosAfterScan, resumed;
  private static final int PREVIEW = 30;
  private TextView status, selection, title, empty;
  private GridView grid;
  private EditText tags, search;
  private Button groupFilter;
  private LinearLayout dropPanel, dropTargets;
  private int dropOffset;
  private DragSelection activeDrag;
  private View dragSource;

  private static final class DragSelection {
    final List<String> ids;
    boolean consumed;

    DragSelection(Set<String> selected) {
      ids = List.copyOf(selected);
    }
  }
  private final List<JSONObject> rows = new ArrayList<>();
  private final Set<String> selected = new LinkedHashSet<>();
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final ExecutorService thumbs =
      new ThreadPoolExecutor(
          2,
          2,
          0L,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(72),
          new ThreadPoolExecutor.DiscardPolicy());
  private final LruCache<String, Bitmap> cache =
      new LruCache<>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
          return value.getAllocationByteCount();
        }
      };
  private String mode = "local", group = "", editing = "";
  private int offset = 0;
  private boolean binding = false, busy = false;
  private GridAdapter adapter;
  private final BroadcastReceiver refresh =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
          try {
            if (mode.equals("local")
                && !group.isEmpty()
                && !group.equals("__unorganized")
                && store.query("SELECT name FROM groups_table WHERE name=?", group).isEmpty()) {
              List<JSONObject> completed =
                  store.query(
                      "SELECT payload FROM tasks WHERE type='rename' AND state='done' AND"
                          + " json_extract(payload,'$.finished')=1 AND"
                          + " json_extract(payload,'$.group')=? ORDER BY updated DESC LIMIT 1",
                      group);
              if (!completed.isEmpty()) {
                group = new JSONObject(completed.get(0).getString("payload")).getString("target");
                updateLibraryChrome();
              }
            }
          } catch (Exception error) {
            MainActivity.this.error(error);
          }
          load();
        }
      };

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    store = new Store(this);
    media = new Media(this, store);
    openPhotosAfterScan = saved == null && Intent.ACTION_MAIN.equals(getIntent().getAction());
    build();
    if (saved != null) restoreLibrary(saved);
    registerReceiver(
        refresh, new IntentFilter("dev.pimg.android.REFRESH"), Context.RECEIVER_NOT_EXPORTED);
    if (!saveTags()) load();
    else scan();
  }

  @Override
  public void onUserInteraction() {
    super.onUserInteraction();
    openPhotosAfterScan = false;
  }

  @Override
  protected void onResume() {
    super.onResume();
    resumed = true;
    if (!busy) maybeOpenPhotos();
  }

  @Override protected void onPause() {
    resumed = false;
    super.onPause();
  }

  @Override
  protected void onStop() {
    cancelLocalDrag();
    super.onStop();
  }

  @Override
  protected void onDestroy() {
    unregisterReceiver(refresh);
    io.shutdown();
    thumbs.shutdownNow();
    cache.evictAll();
    super.onDestroy();
  }

  int dp(int v) {
    return (int) (v * getResources().getDisplayMetrics().density + .5f);
  }

  private void build() {
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(GalleryUi.PAPER);
    root.setFocusableInTouchMode(true);
    getWindow().setDecorFitsSystemWindows(false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    setContentView(root);
    root.setOnApplyWindowInsetsListener((v, insets) -> {
      android.graphics.Insets safe = insets.getInsets(
          WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
      v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
      return insets;
    });
    LinearLayout header = line();
    header.setPadding(dp(16), dp(2), dp(4), 0);
    header.setGravity(Gravity.CENTER_VERTICAL);
    title = new TextView(this);
    title.setText("本机图库");
    title.setTextSize(23);
    title.setTextColor(GalleryUi.INK);
    title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
    GalleryUi.icon(header, R.drawable.ic_search, "搜索素材", GalleryUi.INK)
        .setOnClickListener(v -> toggleSearch());
    GalleryUi.icon(header, R.drawable.ic_more, "图库操作", GalleryUi.INK)
        .setOnClickListener(this::libraryMenu);
    filters = line();
    filters.setPadding(dp(8), 0, dp(8), 0);
    filters.setGravity(Gravity.CENTER_VERTICAL);
    groupFilter = GalleryUi.textButton(this, "全部分组 ▾", GalleryUi.MUTED, this::groups);
    groupFilter.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_folder, 0, 0, 0);
    groupFilter.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(GalleryUi.MUTED));
    groupFilter.setCompoundDrawablePadding(dp(6));
    groupFilter.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    filters.addView(groupFilter, new LinearLayout.LayoutParams(0, -2, 1));
    Button sort = GalleryUi.textButton(this, "整理照片", GalleryUi.TEAL, () -> openViewer(null, true));
    filters.addView(sort);
    status = new TextView(this);
    status.setTextSize(12);
    status.setTextColor(GalleryUi.MUTED);
    status.setPadding(dp(16), dp(4), dp(16), dp(4));
    status.setVisibility(View.GONE);
    root.addView(status);
    search = new EditText(this);
    search.setSingleLine(true);
    search.setHint("搜索名称或标签");
    search.setTextSize(14);
    search.setMinHeight(dp(48));
    search.setPadding(dp(16), dp(4), dp(12), dp(8));
    search.setVisibility(View.GONE);
    root.addView(search);
    search.addTextChangedListener(
        new TextWatcher() {
          public void beforeTextChanged(CharSequence s, int a, int c, int f) {}

          public void onTextChanged(CharSequence s, int a, int b, int c) {
            if (binding || !saveTags()) return;
            closeDetail();
            offset = 0;
            selected.clear();
            load();
          }

          public void afterTextChanged(Editable e) {}
        });
    toolbar = line();
    button(
        toolbar,
        "全选本页",
        () -> {
          if (!saveTags()) return;
          for (JSONObject row : rows) selected.add(row.optString("id"));
          updateSelection();
          adapter.notifyDataSetChanged();
        });
    button(toolbar, "加入分组", this::addGroup);
    button(toolbar, "同步 ↓↑", this::sync);
    button(toolbar, "完成", this::endSelection);
    selection = new TextView(this);
    selection.setTextSize(12);
    selection.setPadding(dp(16), dp(4), dp(16), dp(4));
    selection.setTextColor(GalleryUi.MUTED);
    root.addView(selection);
    selection.setOnLongClickListener(v -> beginLocalDrag(v));
    dropPanel = new LinearLayout(this);
    dropPanel.setOrientation(LinearLayout.VERTICAL);
    root.addView(dropPanel);
    dropTargets = new LinearLayout(this);
    dropTargets.setOrientation(LinearLayout.HORIZONTAL);
    dropPanel.addView(dropTargets);
    dropPanel.setVisibility(View.GONE);
    grid = new GridView(this);
    grid.setNumColumns(GridView.AUTO_FIT);
    grid.setColumnWidth(dp(108));
    grid.setHorizontalSpacing(dp(2));
    grid.setVerticalSpacing(dp(2));
    grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
    adapter = new GridAdapter();
    grid.setAdapter(adapter);
    FrameLayout content = new FrameLayout(this);
    content.addView(grid, new FrameLayout.LayoutParams(-1, -1));
    emptyPanel = new LinearLayout(this);
    emptyPanel.setOrientation(LinearLayout.VERTICAL);
    emptyPanel.setGravity(Gravity.CENTER);
    emptyPanel.setPadding(dp(24), 0, dp(24), 0);
    empty = new TextView(this);
    empty.setGravity(Gravity.CENTER);
    empty.setTextSize(17);
    empty.setTextColor(GalleryUi.INK);
    emptyPanel.addView(empty);
    emptyAction = GalleryUi.textButton(this, "授权 / 重选", GalleryUi.TEAL, this::emptyAction);
    emptyPanel.addView(emptyAction);
    content.addView(emptyPanel, new FrameLayout.LayoutParams(-1, -1));
    grid.setEmptyView(emptyPanel);
    root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
    grid.setOnItemClickListener((parent, view, position, id) -> openItem(rows.get(position)));
    grid.setOnItemLongClickListener(
        (parent, view, position, id) -> {
          toggle(rows.get(position).optString("id"));
          return true;
        });
    detailPanel = new LinearLayout(this);
    detailPanel.setOrientation(LinearLayout.VERTICAL);
    detailPanel.setPadding(dp(8), 0, dp(8), 0);
    root.addView(detailPanel);
    detailPanel.setVisibility(View.GONE);
    tags = new EditText(this);
    tags.setSingleLine(false);
    tags.setMaxLines(2);
    tags.setTextSize(13);
    tags.setHint("标签，用逗号分隔");
    tags.setEnabled(false);
    detailPanel.addView(tags);
    tags.addTextChangedListener(
        new TextWatcher() {
          public void beforeTextChanged(CharSequence s, int a, int c, int f) {}

          public void onTextChanged(CharSequence s, int a, int b, int c) {
            if (!binding) saveTags();
          }

          public void afterTextChanged(Editable e) {}
        });
    LinearLayout manageLine = new LinearLayout(this);
    detailPanel.addView(manageLine);
    button(manageLine, "管理当前素材分组", this::manageGroups);
    button(manageLine, "打开 / 播放", this::openMedia);
    button(manageLine, "完成", () -> { if (saveTags()) closeDetail(); });
    page = line();
    pageBack = button(page, "上一页", () -> pageBy(-1));
    pageNext = button(page, "下一页", () -> pageBy(1));
    tabs = line();
    tabs.setBackgroundColor(Color.WHITE);
    localTab = button(tabs, "本机", () -> switchMode("local"));
    remoteTab = button(tabs, "NAS", () -> switchMode("remote"));
    button(tabs, "传输", () -> new AlertDialog.Builder(this).setTitle("传输")
        .setItems(new String[] {"查看与暂停队列", "相册自动上传"}, (d, i) -> {
          if (i == 0) queue(); else autoUpload();
        }).show());
    updateLibraryChrome();
    updateSelection();
  }

  private LinearLayout line() {
    LinearLayout line = new LinearLayout(this);
    root.addView(line);
    return line;
  }

  private Button button(LinearLayout line, String text, Runnable action) {
    Button b = GalleryUi.textButton(this, text, GalleryUi.INK, action);
    b.setPadding(dp(3), 0, dp(3), 0);
    line.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    return b;
  }

  private void updateLibraryChrome() {
    boolean local = mode.equals("local");
    title.setText(local ? "本机图库" : "NAS 素材库");
    filters.setVisibility(local && !selecting ? View.VISIBLE : View.GONE);
    groupFilter.setText(group.isEmpty() ? "全部分组 ▾" : group.equals("__unorganized") ? "待整理 ▾" : group + " ▾");
    localTab.setTextColor(local ? GalleryUi.TEAL : GalleryUi.MUTED);
    remoteTab.setTextColor(local ? GalleryUi.MUTED : GalleryUi.TEAL);
    localTab.setSelected(local);
    remoteTab.setSelected(!local);
    localTab.setBackgroundColor(local ? 0xffe0eee8 : Color.TRANSPARENT);
    remoteTab.setBackgroundColor(local ? Color.TRANSPARENT : 0xffe0eee8);
  }

  private void pageBy(int direction) {
    if (!saveTags() || (direction > 0 && !hasNext)) return;
    closeDetail();
    offset = Math.max(0, offset + direction * 72);
    selected.clear();
    load();
    grid.setSelection(0);
  }

  private void toggleSearch() {
    if (!saveTags()) return;
    boolean open = search.getVisibility() != View.VISIBLE;
    search.setVisibility(open ? View.VISIBLE : View.GONE);
    if (open) {
      search.requestFocus();
      getSystemService(android.view.inputmethod.InputMethodManager.class)
          .showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    } else {
      search.setText("");
      getSystemService(android.view.inputmethod.InputMethodManager.class)
          .hideSoftInputFromWindow(search.getWindowToken(), 0);
      root.requestFocus();
    }
  }

  private void emptyAction() {
    if (!saveTags()) return;
    if (!group.isEmpty() || search.length() > 0) {
      group = "";
      offset = 0;
      closeDetail();
      search.setText("");
      updateLibraryChrome();
      load();
    } else if (mode.equals("local")) permissions();
    else connection();
  }

  private void libraryMenu(View anchor) {
    if (!saveTags()) return;
    PopupMenu popup = new PopupMenu(this, anchor);
    boolean local = mode.equals("local");
    if (!selecting) menuItem(popup, "选择素材", () -> {
      selecting = true;
      updateSelection();
      adapter.notifyDataSetChanged();
    });
    if (local && selected.size() == 1)
      menuItem(popup, "标签与分组", () -> showAssetDetail(selected.iterator().next()));
    if (local) {
      ArrayList<String> ids = new ArrayList<>(selected);
      if (ids.isEmpty() && !editing.isEmpty()) ids.add(editing);
      if (!ids.isEmpty()) menuItem(popup, "整份回收", () -> startActivity(
          new Intent(this, TrashActivity.class).putStringArrayListExtra("ids", ids)));
      if (ids.size() == 1) menuItem(popup, "图片裁剪", () -> startActivity(
          new Intent(this, CropActivity.class).putExtra("id", ids.get(0))));
      menuItem(popup, "音频截取 / 拼接", () -> startActivity(
          new Intent(this, AudioEditActivity.class).putStringArrayListExtra("ids", ids)));
      menuItem(popup, "视频裁剪 / 拼接", () -> startActivity(
          new Intent(this, VideoEditActivity.class).putStringArrayListExtra("ids", ids)));
    }
    if (local) {
      menuItem(popup, "分组改名", this::renameGroup);
      menuItem(popup, "授权 / 重选", this::permissions);
      menuItem(popup, "回收站", () -> startActivity(new Intent(this, TrashActivity.class)));
    }
    menuItem(popup, local ? "同步到 NAS" : "下载到本机", this::sync);
    menuItem(popup, "连接 NAS", this::connection);
    menuItem(popup, "刷新", () -> { if (local) scan(); else refreshRemote(); });
    popup.show();
  }

  private void menuItem(PopupMenu popup, String label, Runnable action) {
    popup.getMenu().add(label).setOnMenuItemClickListener(item -> { action.run(); return true; });
  }

  private void endSelection() {
    if (!saveTags()) return;
    closeDetail();
    selected.clear();
    selecting = false;
    updateSelection();
    adapter.notifyDataSetChanged();
  }

  private void closeDetail() {
    editing = "";
    detailPanel.setVisibility(View.GONE);
    status.setVisibility(View.GONE);
  }

  private void showAssetDetail(String id) {
    try { detail(store.asset(id)); }
    catch (Exception e) { error(e); }
  }

  private String origin() {
    return getSharedPreferences("settings", 0).getString("origin", "https://192.168.1.4:18443");
  }

  private void switchMode(String next) {
    if (!saveTags()) return;
    mode = next;
    group = "";
    offset = 0;
    selected.clear();
    selecting = false;
    closeDetail();
    updateLibraryChrome();
    load();
  }

  private void load() {
    if (store == null) return;
    cancelLocalDrag();
    try {
      rows.clear();
      String q = search == null ? "" : search.getText().toString();
      if (mode.equals("local")) {
        rows.addAll(store.localPage(group, q, offset));
      } else {
        for (JSONObject row :
            store.query(
                "SELECT data FROM remote WHERE origin=? AND"
                    + " (instr(lower(json_extract(data,'$.name')),lower(?))>0 OR"
                    + " instr(lower(json_extract(data,'$.tags')),lower(?))>0) ORDER BY rowid LIMIT"
                    + " 73 OFFSET ?",
                origin(),
                q,
                q,
                Integer.toString(offset))) rows.add(new JSONObject(row.getString("data")));
      }
      if (rows.isEmpty() && offset > 0) {
        offset = 0;
        load();
        return;
      }
      hasNext = rows.size() > 72;
      if (hasNext) rows.remove(72);
      page.setVisibility(offset > 0 || hasNext ? View.VISIBLE : View.GONE);
      pageBack.setEnabled(offset > 0);
      pageNext.setEnabled(hasNext);
      selected.retainAll(rows.stream().map(j -> j.optString("id")).toList());
      boolean filtered = !group.isEmpty() || !q.isEmpty();
      empty.setText(filtered ? "没有匹配的素材" : mode.equals("local") ? "本机图库暂无素材" : "暂无 NAS 素材");
      emptyAction.setText(filtered ? "清除筛选" : mode.equals("local") ? "授权 / 重选" : "连接 NAS");
      adapter.notifyDataSetChanged();
      updateSelection();
    } catch (Exception e) {
      error(e);
    }
  }

  private void updateSelection() {
    filters.setVisibility(mode.equals("local") && !selecting ? View.VISIBLE : View.GONE);
    tabs.setVisibility(selecting ? View.GONE : View.VISIBLE);
    toolbar.setVisibility(selecting ? View.VISIBLE : View.GONE);
    selection.setVisibility(selecting ? View.VISIBLE : View.GONE);
    selection.setText("已选 " + selected.size() + " 项" +
        (mode.equals("local") && !selected.isEmpty() ? "　长按可拖入分组" : ""));
    selection.setContentDescription("拖动所选 " + selected.size() + " 项");
    renderDropTargets();
  }

  private void cancelLocalDrag() {
    activeDrag = null;
    if (dragSource != null) dragSource.cancelDragAndDrop();
    dragSource = null;
  }

  private boolean beginLocalDrag(View source) {
    if (!mode.equals("local") || busy || selected.isEmpty() || !saveTags()) return false;
    activeDrag = new DragSelection(selected);
    dragSource = source;
    ClipData data = new ClipData("Pimg本地归类", new String[] {"application/vnd.pimg.selection"}, new ClipData.Item(""));
    final int count = activeDrag.ids.size();
    View.DragShadowBuilder shadow = new View.DragShadowBuilder() {
      @Override public void onProvideShadowMetrics(Point size, Point touch) {
        size.set(dp(72), dp(36));
        touch.set(dp(36), dp(34));
      }

      @Override public void onDrawShadow(Canvas canvas) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.rgb(22, 124, 114));
        canvas.drawRoundRect(0, 0, dp(72), dp(36), dp(8), dp(8), paint);
        paint.setColor(Color.WHITE);
        paint.setTextSize(dp(14));
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(count + " 项", dp(36), dp(23), paint);
      }
    };
    if (!source.startDragAndDrop(data, shadow, activeDrag, 0)) {
      activeDrag = null;
      dragSource = null;
      toast("未能开始拖动，可使用加入分组按钮");
      return false;
    }
    return true;
  }

  private void renderDropTargets() {
    if (dropPanel == null) return;
    boolean visible = mode.equals("local") && !selected.isEmpty();
    dropPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
    if (!visible) {
      dropOffset = 0;
      return;
    }
    dropTargets.removeAllViews();
    try {
      List<JSONObject> targets = store.query("SELECT name FROM groups_table WHERE name!='' ORDER BY name LIMIT 4 OFFSET ?", Integer.toString(dropOffset));
      if (targets.isEmpty() && dropOffset > 0) {
        dropOffset = 0;
        renderDropTargets();
        return;
      }
      if (dropOffset > 0) button(dropTargets, "前组", () -> { dropOffset = Math.max(0, dropOffset - 3); renderDropTargets(); });
      for (int i = 0; i < Math.min(3, targets.size()); i++) {
        String name = targets.get(i).getString("name");
        Button target = button(dropTargets, name, () -> new AlertDialog.Builder(this)
            .setTitle("目标分组")
            .setMessage(name + "\n\n长按已选素材或选择栏，拖到此分组；也可用加入分组按钮。")
            .setPositiveButton("知道了", null).show());
        GalleryUi.chip(target, 0xffe0eee8, 8);
        target.setMaxLines(1);
        target.setEllipsize(TextUtils.TruncateAt.END);
        target.setContentDescription("拖入分组 " + name);
        target.setOnDragListener((v, event) -> receiveGroupDrop(target, name, event));
      }
      if (targets.size() > 3) button(dropTargets, "后组", () -> { dropOffset += 3; renderDropTargets(); });
      if (targets.isEmpty()) button(dropTargets, "先创建分组", this::addGroup);
    } catch (Exception e) {
      error(e);
    }
  }

  private boolean receiveGroupDrop(Button target, String name, DragEvent event) {
    if (event.getAction() == DragEvent.ACTION_DRAG_ENDED) {
      target.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(230, 240, 241)));
      if (event.getLocalState() == activeDrag) {
        activeDrag = null;
        dragSource = null;
      }
      return true;
    }
    DragSelection drag = ownedDrag(event.getLocalState());
    if (drag == null) return false;
    switch (event.getAction()) {
      case DragEvent.ACTION_DRAG_STARTED:
      case DragEvent.ACTION_DRAG_LOCATION:
        return true;
      case DragEvent.ACTION_DRAG_ENTERED:
        target.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(150, 216, 194)));
        return true;
      case DragEvent.ACTION_DRAG_EXITED:
        target.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(230, 240, 241)));
        return true;
      case DragEvent.ACTION_DROP:
        drag.consumed = true;
        if (!saveTags()) return false;
        try {
          store.enqueueCopies(drag.ids, name, true);
          TransferService.scheduleLocal(this);
          toast("已为 " + drag.ids.size() + " 项追加“" + name + "”；复制进度见传输");
          return true;
        } catch (Exception e) {
          error(e);
          return false;
        }
      default:
        return false;
    }
  }

  private DragSelection ownedDrag(Object state) {
    DragSelection drag = activeDrag;
    return drag != null && state == drag && !drag.consumed && mode.equals("local") && !busy && !isDestroyed()
        ? drag : null;
  }

  private void toggle(String id) {
    if (!saveTags()) {
      adapter.notifyDataSetChanged();
      return;
    }
    if (!selected.add(id)) selected.remove(id);
    selecting = !selected.isEmpty();
    updateSelection();
    adapter.notifyDataSetChanged();
  }

  private void openItem(JSONObject item) {
    if (selecting) toggle(item.optString("id"));
    else if (mode.equals("local")) openViewer(item, false);
    else detail(item);
  }

  private void detail(JSONObject item) {
    if (!saveTags()) return;
    try {
      editing = mode.equals("local") ? item.getString("id") : "";
      detailPanel.setVisibility(View.VISIBLE);
      LinearLayout actions = (LinearLayout) detailPanel.getChildAt(1);
      actions.getChildAt(0).setVisibility(mode.equals("local") ? View.VISIBLE : View.GONE);
      actions.getChildAt(1).setVisibility(mode.equals("local") ? View.VISIBLE : View.GONE);
      status.setVisibility(View.VISIBLE);
      binding = true;
      tags.setText(
          String.join(
              ", ",
              Store.strings(
                  mode.equals("local")
                      ? new JSONArray(store.asset(editing).getString("tags"))
                      : item.getJSONArray("tags"))));
      tags.setEnabled(mode.equals("local"));
      binding = false;
      status.setText(
          item.getString("name")
              + " · "
              + android.text.format.Formatter.formatFileSize(this, item.getLong("size"))
              + (mode.equals("local")
                  ? " · " + String.join(" / ", store.groups(editing))
                  : " · NAS"));
    } catch (Exception e) {
      binding = false;
      error(e);
    }
  }

  private boolean saveTags() {
    if (binding || editing.isEmpty() || tags == null) return true;
    try {
      List<String> values = Core.tags(tags.getText().toString());
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET tags=? WHERE id=?",
              new Object[] {new JSONArray(values).toString(), editing});
      tags.setError(null);
      return true;
    } catch (Exception e) {
      tags.setError(TransferService.friendly(e));
      return false;
    }
  }

  private void permissions() {
    openPhotosAfterScan = mode.equals("local") && rows.isEmpty() && group.isEmpty() && search.length() == 0;
    requestPermissions(
        new String[] {
          Manifest.permission.READ_MEDIA_IMAGES,
          Manifest.permission.READ_MEDIA_VIDEO,
          Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
          Manifest.permission.READ_MEDIA_AUDIO,
          Manifest.permission.POST_NOTIFICATIONS
        },
        10);
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] p, int[] results) {
    super.onRequestPermissionsResult(request, p, results);
    if (request == 10) scan();
  }

  private void scan() {
    if (!saveTags()) return;
    work(
        "读取已获授权的系统媒体…",
        () -> media.scan(),
        () -> {
          load();
          status.setText(media.access());
          status.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
          maybeOpenPhotos();
        });
  }

  private void maybeOpenPhotos() {
    if (!openPhotosAfterScan || !resumed || isFinishing()) return;
    openPhotosAfterScan = false;
    if (!mode.equals("local") || rows.isEmpty()) return;
    try {
      if (!store.query("SELECT id FROM assets WHERE available=1 AND trashed=0 AND mime LIKE 'image/%' LIMIT 1").isEmpty())
        openViewer(null, true);
    } catch (Exception e) { error(e); }
  }

  private void groups() {
    if (!mode.equals("local")) {
      toast("NAS页显示全部素材；下载会保留远端分组");
      return;
    }
    try {
      List<String> names = new ArrayList<>(List.of("全部素材", "待整理（缺分组或标签）"));
      for (JSONObject row : store.query("SELECT name FROM groups_table ORDER BY name"))
        names.add(row.getString("name"));
      new AlertDialog.Builder(this)
          .setTitle("本地分组")
          .setItems(
              names.toArray(new String[0]),
              (d, i) -> {
                if (!saveTags()) return;
                group = i == 0 ? "" : i == 1 ? "__unorganized" : names.get(i);
                closeDetail();
                updateLibraryChrome();
                offset = 0;
                selected.clear();
                load();
              })
          .setNegativeButton("关闭", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  private void renameGroup() {
    if (!mode.equals("local")) {
      toast("这里只改本地受管分组");
      return;
    }
    if (!saveTags()) return;
    try {
      List<JSONObject> pending =
          store.query("SELECT * FROM tasks WHERE type='rename' AND state!='done' LIMIT 1");
      if (!pending.isEmpty()) {
        JSONObject task = pending.get(0), payload = new JSONObject(task.getString("payload"));
        new AlertDialog.Builder(this)
            .setTitle("分组改名待恢复")
            .setMessage(
                payload.optString("group")
                    + " → "
                    + payload.optString("target")
                    + "\n"
                    + task.getString("error")
                    + "\n改名未完成，本库整理和传输暂缓。已进入移动只能恢复；尚未移动可取消，已预留空目录保留。")
            .setPositiveButton(
                "恢复改名",
                (d, w) -> {
                  try {
                    store
                        .getWritableDatabase()
                        .execSQL(
                            "UPDATE tasks SET state='queued' WHERE id=? AND state IN"
                                + " ('failed','paused')",
                            new Object[] {task.optString("id")});
                    TransferService.scheduleLocal(this);
                  } catch (Exception e) {
                    error(e);
                  }
                })
            .setNeutralButton(
                "取消未移动任务",
                (d, w) -> {
                  try {
                    GroupRename.cancel(store, task.optString("id"));
                    toast("已取消，文件与目录保留");
                  } catch (Exception e) {
                    error(e);
                  }
                })
            .setNegativeButton("关闭", null)
            .show();
        return;
      }
      List<JSONObject> names =
          store.query(
              "SELECT name,EXISTS(SELECT 1 FROM album_map WHERE group_name=name) AS source FROM"
                  + " groups_table ORDER BY name");
      if (names.isEmpty()) {
        toast("尚无本地分组");
        return;
      }
      String[] labels = new String[names.size()];
      for (int i = 0; i < labels.length; i++)
        labels[i] =
            names.get(i).getString("name")
                + (names.get(i).getInt("source") == 1 ? " · 原相册来源（只读）" : "");
      new AlertDialog.Builder(this)
          .setTitle("选择要改名的本地分组")
          .setItems(
              labels,
              (d, index) -> {
                try {
                  JSONObject chosen = names.get(index);
                  if (chosen.getInt("source") == 1) {
                    toast("手机原相册来源不可改名");
                    return;
                  }
                  String old = chosen.getString("name");
                  EditText input = new EditText(this);
                  input.setSingleLine(true);
                  input.setHint("新的分组名称");
                  new AlertDialog.Builder(this)
                      .setTitle("改名“" + old + "”")
                      .setMessage(
                          "会移动此组全部受管文件到新目录，其他组、素材ID和标签保留。目标组或实际目录已存在时拒绝。操作期间本库整理/传输暂缓；NAS旧组不会自动删除。")
                      .setView(input)
                      .setPositiveButton(
                          "确认改名",
                          (dialog, w) -> {
                            try {
                              GroupRename.enqueue(store, old, input.getText().toString());
                              TransferService.scheduleLocal(this);
                              toast("改名已进入本地队列");
                            } catch (Exception e) {
                              error(e);
                            }
                          })
                      .setNegativeButton("取消", null)
                      .show();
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

  private void manageGroups() {
    if (!mode.equals("local") || editing.isEmpty()) {
      toast("先点击一个本机素材");
      return;
    }
    if (!saveTags()) return;
    try {
      String id = editing;
      List<JSONObject> pending =
          store.query(
              "SELECT * FROM tasks WHERE asset=? AND type='remove' AND state!='done' LIMIT 1", id);
      if (!pending.isEmpty()) {
        JSONObject task = pending.get(0);
        new AlertDialog.Builder(this)
            .setTitle("本地移除待恢复")
            .setMessage(task.getString("error") + "\n已记录保留位置的任务必须恢复完成；尚未进入删除步骤的等待/失败任务可取消，原归属保留。")
            .setPositiveButton(
                "重试",
                (d, w) -> {
                  try {
                    store
                        .getWritableDatabase()
                        .execSQL(
                            "UPDATE tasks SET state='queued' WHERE id=? AND state IN"
                                + " ('failed','paused')",
                            new Object[] {task.optString("id")});
                    TransferService.scheduleLocal(this);
                  } catch (Exception e) {
                    error(e);
                  }
                })
            .setNeutralButton(
                "取消未删除任务",
                (d, w) -> {
                  try {
                    GroupRemoval.cancelUnprepared(store, task.optString("id"));
                    toast("已取消，文件和归属保留");
                  } catch (Exception e) {
                    error(e);
                  }
                })
            .setNegativeButton("关闭", null)
            .show();
        return;
      }
      List<JSONObject> memberships =
          store.query(
              "SELECT group_name,managed,content_hash FROM copies WHERE asset=? AND state='ready'"
                  + " AND group_name!='' ORDER BY group_name",
              id);
      if (memberships.isEmpty()) {
        toast("当前素材未分组，原件保留");
        return;
      }
      String[] labels = new String[memberships.size()];
      for (int i = 0; i < labels.length; i++) {
        JSONObject row = memberships.get(i);
        labels[i] =
            row.getString("group_name")
                + (row.getInt("managed") == 1 && !row.getString("content_hash").isEmpty()
                    ? " · 移除副本"
                    : " · 原相册来源（只读）");
      }
      new AlertDialog.Builder(this)
          .setTitle("本地分组 · 保留素材与标签")
          .setItems(
              labels,
              (dialog, index) -> {
                try {
                  JSONObject row = memberships.get(index);
                  if (row.getInt("managed") != 1 || row.getString("content_hash").isEmpty()) {
                    toast("原相册来源不可在此移除，不会修改其他App文件");
                    return;
                  }
                  String name = row.getString("group_name");
                  new AlertDialog.Builder(this)
                      .setTitle("移除“" + name + "”归属？")
                      .setMessage(
                          "只删除经核验的Pimg本地分组副本；其他组和标签保留。最后一组先保留一份未分组文件。不会删除NAS分组。存在未完成传输或文件变化时会停止并保留恢复记录。")
                      .setNegativeButton("取消", null)
                      .setPositiveButton(
                          "移除此组副本",
                          (d, w) -> {
                            try {
                              GroupRemoval.enqueue(store, id, name);
                              TransferService.scheduleLocal(this);
                              toast("移除已加入本地队列");
                            } catch (Exception e) {
                              error(e);
                            }
                          })
                      .show();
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

  private void addGroup() {
    if (!mode.equals("local")) {
      toast("请先把NAS素材下载到本机");
      return;
    }
    if (selected.isEmpty()) {
      toast("先勾选一批素材");
      return;
    }
    if (!saveTags()) return;
    EditText input = new EditText(this);
    input.setHint("已有或新分组名称");
    new AlertDialog.Builder(this)
        .setTitle("追加分组 · 保留原组")
        .setMessage("每个分组保存一份真实文件，会增加本机占用。手机原相册文件保留。")
        .setView(input)
        .setPositiveButton(
            "复制归类",
            (d, w) -> {
              try {
                String name = Core.groupName(input.getText().toString());
                if (!saveTags()) return;
                store.enqueueCopies(new ArrayList<>(selected), name, false);
                TransferService.scheduleLocal(this);
                toast("本地复制已加入队列");
              } catch (Exception e) {
                error(e);
              }
            })
        .setNegativeButton("取消", null)
        .show();
  }

  private void sync() {
    String action = mode.equals("local") ? "上传" : "下载";
    new AlertDialog.Builder(this)
        .setTitle("同步范围")
        .setItems(
            new String[] {
              action + "所选 " + selected.size() + " 项",
              action + "全部" + (mode.equals("local") ? "已授权本机素材" : "NAS素材")
            },
            (d, i) -> sync(i == 1))
        .setNegativeButton("取消", null)
        .show();
  }

  private void sync(boolean all) {
    if (!saveTags()) return;
    if (!all && selected.isEmpty()) {
      toast("请先勾选素材，或选择同步全部");
      return;
    }
    final boolean upload = mode.equals("local");
    final List<String> ids = new ArrayList<>(selected);
    final String server = origin();
    try {
      long count =
          all
              ? store
                  .query(
                      upload
                          ? "SELECT COUNT(*) AS n FROM assets WHERE available=1 AND trashed=0"
                          : "SELECT COUNT(*) AS n FROM remote WHERE origin=?",
                      upload ? new String[] {} : new String[] {server})
                  .get(0)
                  .getLong("n")
              : ids.size();
      String message =
          upload
              ? "同步 "
                  + (all ? "全部已授权素材" : "所选 " + count + " 项")
                  + "及其分组、标签。先流式核对SHA-256，NAS已有内容只合并归属，保留NAS原分组。可能消耗移动流量。"
              : "下载 "
                  + (all ? "全部NAS素材" : "所选 " + count + " 项")
                  + "。每组保留真实副本，可能占用原件数倍空间并消耗移动流量。写入前检查本机空间。";
      new AlertDialog.Builder(this)
          .setTitle(upload ? "同步到NAS" : "下载到本机")
          .setMessage(message + "\n当前索引 " + count + " 项；全部同步会先刷新索引。")
          .setPositiveButton(
              "开始",
              (d, w) ->
                  work(
                      "按页准备持久化队列…",
                      () -> {
                        Api api = new Api(this, server);
                        Map<String, String> names = new HashMap<>();
                        if (upload && all) media.scan();
                        if (!upload) {
                          if (all) api.index(store);
                          JSONArray groups =
                              api.json("GET", "/api/library", null).getJSONArray("groups");
                          for (int i = 0; i < groups.length(); i++)
                            names.put(
                                groups.getJSONObject(i).getString("id"),
                                groups.getJSONObject(i).getString("name"));
                        }
                        int page = 0;
                        do {
                          List<String> batch = new ArrayList<>();
                          if (all) {
                            for (JSONObject row :
                                store.query(
                                    upload
                                        ? "SELECT id FROM assets WHERE available=1 AND trashed=0"
                                            + " ORDER BY id LIMIT 72 OFFSET ?"
                                        : "SELECT id FROM remote WHERE origin=? ORDER BY id LIMIT"
                                            + " 72 OFFSET ?",
                                    upload
                                        ? new String[] {Integer.toString(page)}
                                        : new String[] {server, Integer.toString(page)}))
                              batch.add(row.getString("id"));
                          } else batch.addAll(ids);
                          for (String id : batch) {
                            JSONObject payload = new JSONObject();
                            if (!upload) {
                              JSONObject item = api.json("GET", "/api/assets/" + id, null);
                              JSONArray groups = new JSONArray();
                              for (String remoteGroup :
                                  Store.strings(item.getJSONArray("group_ids"))) {
                                String name = names.get(remoteGroup);
                                if (name == null) throw new IOException("远端分组已变化，请刷新后重试；已排队任务保留");
                                groups.put(Core.groupName(name));
                              }
                              payload.put("remote", item).put("groups", groups);
                            }
                            store.enqueue(upload ? "upload" : "download", id, server, payload);
                          }
                          page += batch.size();
                          if (!all || batch.size() < 72) break;
                        } while (!Thread.currentThread().isInterrupted());
                      },
                      () -> {
                        try {
                          TransferService.schedule(this);
                          toast("任务已保存，可在传输页暂停、重试");
                        } catch (Exception e) {
                          error(e);
                        }
                      }))
          .setNegativeButton("取消", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  private void refreshRemote() {
    if (!saveTags()) return;
    work(
        "读取NAS索引…",
        () -> new Api(this, origin()).index(store),
        () -> {
          status.setText("NAS索引已更新；内容SHA-256在传输时再次核验");
          load();
        });
  }

  private void queue() {
    try {
      StringBuilder text = new StringBuilder();
      for (JSONObject task : store.query("SELECT * FROM tasks ORDER BY updated DESC LIMIT 60")) {
        JSONObject payload = new JSONObject(task.getString("payload"));
        String label =
            switch (task.getString("type")) {
              case "copy" -> "本地归类";
              case "remove" -> "移除本地分组";
              case "rename" -> "本地分组改名";
              case "upload" -> "上传";
              case "auto_upload" -> "自动上传";
              case "trash" -> "整份回收/还原（从回收站恢复）";
              case "crop" -> "图片裁剪（从裁剪入口恢复）";
              case "video_edit" -> "视频编辑（从视频入口恢复）";
              case "audio_edit" -> "音频编辑（从音频入口恢复）";
              default -> "下载";
            };
        String state =
            switch (task.getString("state")) {
              case "queued" -> "等待中";
              case "running" -> "进行中";
              case "done" ->
                  task.getString("error").startsWith("用户取消")
                          || task.getString("error").startsWith("源变化取消")
                      ? "已取消"
                      : "已完成";
              case "failed" -> "待重试";
              case "paused" -> "已暂停";
              default -> "未知";
            };
        String name =
            payload.has("remote") ? payload.getJSONObject("remote").optString("name") : "";
        if (task.getString("type").equals("rename"))
          name = payload.optString("group") + " → " + payload.optString("target");
        if (name.isEmpty()) {
          List<JSONObject> item =
              store.query("SELECT name FROM assets WHERE id=?", task.getString("asset"));
          if (!item.isEmpty()) name = item.get(0).getString("name");
        }
        text.append(name)
            .append("\n")
            .append(label)
            .append(" · ")
            .append(state)
            .append(
                payload.has("offset")
                    ? " · "
                        + android.text.format.Formatter.formatFileSize(
                            this, payload.getLong("offset"))
                    : "")
            .append("\n");
        if (!task.getString("error").isEmpty()) text.append(task.getString("error")).append("\n");
      }
      new AlertDialog.Builder(this)
          .setTitle("传输与本地复制（最近60项）")
          .setMessage(text.length() == 0 ? "队列为空" : text.toString())
          .setPositiveButton(
              "重试未完成",
              (d, w) -> {
                try {
                  store
                      .getWritableDatabase()
                      .execSQL(
                          "UPDATE tasks SET state='queued',error='' WHERE state IN"
                              + " ('failed','paused') AND type NOT IN"
                              + " ('auto_upload','crop','audio_edit','video_edit','trash')");
                  TransferService.scheduleLocal(this);
                  TransferService.schedule(this);
                } catch (Exception e) {
                  error(e);
                }
              })
          .setNeutralButton(
              "暂停",
              (d, w) -> {
                try {
                  new AutoUpload(this, store).disable("用户暂停全部传输；自动上传已关闭");
                } catch (Exception e) {
                  error(e);
                  return;
                }
                store
                    .getWritableDatabase()
                    .execSQL("UPDATE tasks SET state='paused' WHERE state IN ('queued','running')");
                getSystemService(JobScheduler.class).cancel(TransferService.JOB);
                getSystemService(JobScheduler.class).cancel(TransferService.JOB + 1);
                toast("暂停请求已发送，已保存内容保留");
              })
          .setNegativeButton("关闭", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  private void openMedia() {
    if (!saveTags()) return;
    if (editing.isEmpty()) {
      toast("先点击一个本机素材");
      return;
    }
    try { openViewer(store.asset(editing), false); }
    catch (Exception e) { error(e); }
  }

  private void openViewer(JSONObject item, boolean photosOnly) {
    if (!saveTags()) return;
    Intent viewer = new Intent(this, PreviewActivity.class).putExtra("gallery", true)
        .putExtra("photos", photosOnly).putExtra("group", group).putExtra("search", search.getText().toString());
    if (item != null) {
      viewer.putExtra("id", item.optString("id"));
      for (int i = 0; i < rows.size(); i++) {
        if (rows.get(i).optString("id").equals(item.optString("id"))) {
          viewer.putExtra("index", offset + i);
          break;
        }
      }
    }
    closeDetail();
    startActivityForResult(viewer, PREVIEW);
  }

  @Override protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    state.putString("mode", mode);
    state.putString("group", group);
    state.putInt("offset", offset);
    state.putString("search", search.getText().toString());
    state.putBoolean("searchOpen", search.getVisibility() == View.VISIBLE);
    state.putBoolean("selecting", selecting);
    state.putStringArrayList("selected", new ArrayList<>(selected));
    state.putString("editing", editing);
    state.putString("draft", tags.getText().toString());
  }

  private void restoreLibrary(Bundle state) {
    mode = state.getString("mode", "local");
    group = state.getString("group", "");
    offset = state.getInt("offset");
    binding = true;
    search.setText(state.getString("search", ""));
    search.setVisibility(state.getBoolean("searchOpen") ? View.VISIBLE : View.GONE);
    binding = false;
    selecting = state.getBoolean("selecting");
    ArrayList<String> savedIds = state.getStringArrayList("selected");
    if (savedIds != null) selected.addAll(savedIds);
    updateLibraryChrome();
    String id = state.getString("editing", "");
    if (!id.isEmpty()) {
      showAssetDetail(id);
      tags.setText(state.getString("draft", ""));
    }
  }

  private void autoConnectionChanged() throws Exception {
    AutoUpload auto = new AutoUpload(this, store);
    JSONObject state = auto.state();
    if (state.optBoolean("enabled")
        && (!origin().equals(state.optString("origin"))
            || !auto.ca(state.optString("origin")).equals(state.optString("ca"))))
      auto.disable("连接地址或可信CA已变化；请重新确认自动上传");
  }

  private void autoUpload() {
    if (!saveTags()) return;
    try {
      AutoUpload auto = new AutoUpload(this, store);
      JSONObject config = auto.state();
      String text =
          (config.optBoolean("enabled") ? "已启用" : "已关闭")
              + "\n"
              + config.optString("origin", origin())
              + "\n"
              + config.optString("status")
              + "\n\n普通后台任务，约每15分钟可检查一次；实际时间由系统决定，不保证实时。只追加到NAS，不删除原相册或远端旧组。关闭后停止后续请求，在途请求可能已提交。";
      new AlertDialog.Builder(this)
          .setTitle("相册自动上传")
          .setMessage(text)
          .setPositiveButton("选择范围 / 启用", (d, w) -> autoConfigure())
          .setNeutralButton(
              config.optBoolean("enabled") ? "关闭自动上传" : "取消旧自动待办",
              (d, w) -> {
                try {
                  if (config.optBoolean("enabled")) auto.disable("用户关闭自动上传；断点保留，相同策略重新确认可恢复");
                  else auto.discard();
                  toast("自动上传已关闭");
                } catch (Exception e) {
                  error(e);
                }
              })
          .setNegativeButton("关闭窗口", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  private void autoConfigure() {
    try {
      AutoUpload auto = new AutoUpload(this, store);
      JSONObject old = auto.state();
      List<JSONObject> albums =
          store.query("SELECT source,group_name FROM album_map ORDER BY group_name");
      if (albums.isEmpty()) {
        toast("先授权并刷新本机相册；自动上传只选择原相册来源");
        return;
      }
      String server = origin();
      LinearLayout box = new LinearLayout(this);
      box.setOrientation(LinearLayout.VERTICAL);
      box.setPadding(dp(18), 0, dp(18), 0);
      TextView intro = new TextView(this);
      intro.setText("目标：" + server + "\n选择源相册（按卷和路径固定；不会包括未来新相册）：");
      box.addView(intro);
      List<CheckBox> sourceChecks = new ArrayList<>();
      List<String> chosen =
          old.has("sources") ? Store.strings(old.getJSONArray("sources")) : List.of();
      for (JSONObject album : albums) {
        CheckBox check = new CheckBox(this);
        check.setText(
            album.getString("group_name") + "\n" + album.getString("source").replace('\n', '/'));
        check.setChecked(chosen.contains(album.getString("source")));
        box.addView(check);
        sourceChecks.add(check);
      }
      List<CheckBox> typeChecks = new ArrayList<>();
      String[] types = {"image/", "video/", "audio/"};
      String[] names = {"图片", "视频", "音频"};
      for (int i = 0; i < types.length; i++) {
        CheckBox check = new CheckBox(this);
        check.setText(names[i]);
        check.setChecked(
            old.has("types")
                ? Store.strings(old.getJSONArray("types")).contains(types[i])
                : i == 0);
        box.addView(check);
        typeChecks.add(check);
      }
      CheckBox unmetered = new CheckBox(this);
      unmetered.setText("仅非计费网络（通常Wi-Fi；不等于仅局域网）");
      unmetered.setChecked(old.optBoolean("unmetered", true));
      box.addView(unmetered);
      CheckBox charging = new CheckBox(this);
      charging.setText("仅充电时");
      charging.setChecked(old.optBoolean("charging", true));
      box.addView(charging);
      ScrollView scroll = new ScrollView(this);
      scroll.addView(box);
      new AlertDialog.Builder(this)
          .setTitle("自动上传范围与条件")
          .setView(scroll)
          .setPositiveButton(
              "核对并启用",
              (d, w) -> {
                try {
                  List<String> sources = new ArrayList<>(), selectedTypes = new ArrayList<>();
                  for (int i = 0; i < albums.size(); i++)
                    if (sourceChecks.get(i).isChecked())
                      sources.add(albums.get(i).getString("source"));
                  for (int i = 0; i < types.length; i++)
                    if (typeChecks.get(i).isChecked()) selectedTypes.add(types[i]);
                  if (sources.isEmpty() || selectedTypes.isEmpty())
                    throw new IOException("至少选择一个原相册与一种媒体类型");
                  List<JSONObject> amounts =
                      store.query(
                          "SELECT count(*) AS count,coalesce(sum(size),0) AS bytes FROM assets"
                              + " WHERE available=1 AND trashed=0 AND id IN (SELECT cp.asset FROM"
                              + " copies cp JOIN album_map m ON m.group_name=cp.group_name WHERE"
                              + " m.source IN (SELECT value FROM json_each(?))) AND"
                              + " substr(mime,1,instr(mime,'/')) IN (SELECT value FROM"
                              + " json_each(?))",
                          new JSONArray(sources).toString(),
                          new JSONArray(selectedTypes).toString());
                  JSONObject amount = amounts.get(0);
                  new AlertDialog.Builder(this)
                      .setTitle("确认开启自动上传")
                      .setMessage(
                          server
                              + "\n当前范围 "
                              + amount.getLong("count")
                              + " 项，原件约 "
                              + android.text.format.Formatter.formatFileSize(
                                  this, amount.getLong("bytes"))
                              + "。首轮包括现有素材，之后检查新增、内容和标签/分组变化；NAS相同内容不重复存储。\n"
                              + (unmetered.isChecked() ? "仅非计费网络" : "允许计费网络，可能产生流量费用")
                              + "；"
                              + (charging.isChecked() ? "仅充电" : "不要求充电")
                              + "。\n"
                              + "更换策略会取消旧自动待办，已提交远端文件不会撤回。每轮最多比较/上传72个候选，剩余下轮继续；仍需读取所选相册与NAS目录索引，大型库检查会更久。电量不足或系统限额可延迟。")
                      .setPositiveButton(
                          "确认启用",
                          (x, y) -> {
                            try {
                              auto.enable(
                                  server,
                                  sources,
                                  selectedTypes,
                                  unmetered.isChecked(),
                                  charging.isChecked());
                              auto.schedule(true);
                              toast("已启用，等待网络/充电条件与系统调度");
                            } catch (Exception e) {
                              error(e);
                            }
                          })
                      .setNegativeButton("取消", null)
                      .show();
                } catch (Exception e) {
                  error(e);
                }
              })
          .setNegativeButton("取消", null)
          .show();
    } catch (Exception e) {
      error(e);
    }
  }

  private void connection() {
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(18), 0, dp(18), 0);
    EditText url = new EditText(this);
    url.setSingleLine(true);
    url.setText(origin());
    url.setInputType(
        android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    box.addView(url);
    EditText key = new EditText(this);
    key.setHint("访问密钥（只用于本次登录）");
    key.setSingleLine(true);
    key.setInputType(
        android.text.InputType.TYPE_CLASS_TEXT
            | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
    box.addView(key);
    AlertDialog dialog =
        new AlertDialog.Builder(this)
            .setTitle("连接NAS · HTTPS")
            .setMessage("LAN与Tailscale地址分别登录。证书须可信且主机名匹配。应用只加密保存会话，不保存访问密钥。")
            .setView(box)
            .setPositiveButton("登录", null)
            .setNeutralButton("导入公钥CA", null)
            .setNegativeButton("关闭", null)
            .create();
    dialog.getWindow();
    dialog.setOnShowListener(
        d -> {
          dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
          dialog
              .getButton(AlertDialog.BUTTON_POSITIVE)
              .setOnClickListener(
                  v -> {
                    try {
                      String server = Core.origin(url.getText().toString());
                      String accessKey = key.getText().toString();
                      key.setText("");
                      getSharedPreferences("settings", 0)
                          .edit()
                          .putString("origin", server)
                          .apply();
                      autoConnectionChanged();
                      work(
                          "安全登录…",
                          () ->
                              new Api(this, server)
                                  .json(
                                      "POST",
                                      "/api/auth/session",
                                      new JSONObject().put("access_key", accessKey)),
                          () -> {
                            dialog.dismiss();
                            toast("已登录；可刷新NAS素材或重试队列");
                          });
                    } catch (Exception e) {
                      error(e);
                    }
                  });
          dialog
              .getButton(AlertDialog.BUTTON_NEUTRAL)
              .setOnClickListener(
                  v -> {
                    try {
                      String server = Core.origin(url.getText().toString());
                      getSharedPreferences("settings", 0)
                          .edit()
                          .putString("origin", server)
                          .apply();
                      autoConnectionChanged();
                      dialog.dismiss();
                      startActivityForResult(
                          new Intent(Intent.ACTION_OPEN_DOCUMENT)
                              .setType("*/*")
                              .addCategory(Intent.CATEGORY_OPENABLE),
                          20);
                    } catch (Exception e) {
                      error(e);
                    }
                  });
        });
    dialog.show();
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == PREVIEW) {
      load();
      if (result == RESULT_OK && data != null && data.hasExtra("detail")) showAssetDetail(data.getStringExtra("detail"));
      return;
    }
    if (request != 20 || result != RESULT_OK || data == null || data.getData() == null) return;
    Uri uri = data.getData();
    String server = origin();
    work(
        "核对公钥证书…",
        () -> {
          try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("证书不可读");
            byte[] bytes = in.readNBytes(65537);
            if (bytes.length > 65536) throw new IOException("证书过大");
            X509Certificate cert =
                (X509Certificate)
                    CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(bytes));
            cert.checkValidity();
            if (cert.getBasicConstraints() < 0) throw new IOException("请选择CA公钥证书，不是私钥或服务器叶证书");
            String fingerprint =
                Core.hex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
            runOnUiThread(
                () ->
                    new AlertDialog.Builder(this)
                        .setTitle("核对CA指纹")
                        .setMessage(
                            server
                                + "\nSHA-256\n"
                                + fingerprint
                                + "\n请与可信渠道的指纹逐字核对。仅为此地址信任，不修改系统证书库。")
                        .setPositiveButton(
                            "已核对，信任",
                            (d, w) -> {
                              try {
                                getSharedPreferences("settings", 0)
                                    .edit()
                                    .putString(
                                        "ca:" + server,
                                        android.util.Base64.encodeToString(
                                            cert.getEncoded(), android.util.Base64.NO_WRAP))
                                    .apply();
                                autoConnectionChanged();
                                toast("公钥CA已保存，请重新登录");
                              } catch (Exception e) {
                                error(e);
                              }
                            })
                        .setNegativeButton("取消", null)
                        .show());
          }
        },
        () -> {});
  }

  interface Operation {
    void run() throws Exception;
  }

  private void work(String message, Operation operation, Runnable done) {
    if (busy) {
      toast("请等待当前操作完成");
      return;
    }
    busy = true;
    status.setText(message);
    status.setVisibility(View.VISIBLE);
    io.execute(
        () -> {
          try {
            operation.run();
            runOnUiThread(
                () -> {
                  busy = false;
                  if (!isDestroyed()) done.run();
                });
          } catch (Exception e) {
            runOnUiThread(
                () -> {
                  busy = false;
                  error(e);
                });
          }
        });
  }

  private void toast(String text) {
    Toast.makeText(this, text, Toast.LENGTH_LONG).show();
  }

  private void error(Exception e) {
    String text = TransferService.friendly(e);
    status.setText(text);
    status.setVisibility(View.VISIBLE);
    toast(text);
  }

  private final class Tile extends FrameLayout {
    final ImageView picture;
    final TextView kind, caption;
    final CheckBox checkbox;
    final View highlight;

    Tile() {
      super(MainActivity.this);
      setBackgroundColor(0xffdce6e2);
      kind = new TextView(MainActivity.this);
      kind.setGravity(Gravity.CENTER);
      kind.setTextColor(GalleryUi.MUTED);
      addView(kind, new FrameLayout.LayoutParams(-1, -1));
      picture = new ImageView(MainActivity.this);
      picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
      addView(picture, new FrameLayout.LayoutParams(-1, -1));
      caption = new TextView(MainActivity.this);
      caption.setSingleLine();
      caption.setEllipsize(TextUtils.TruncateAt.END);
      caption.setTextColor(Color.WHITE);
      caption.setTextSize(12);
      caption.setBackgroundColor(0xaa182623);
      caption.setPadding(dp(6), dp(4), dp(6), dp(4));
      addView(caption, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
      highlight = new View(MainActivity.this);
      android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
      border.setColor(0x44216f60);
      border.setStroke(dp(3), GalleryUi.TEAL);
      highlight.setBackground(border);
      highlight.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      addView(highlight, new FrameLayout.LayoutParams(-1, -1));
      checkbox = new CheckBox(MainActivity.this);
      checkbox.setButtonTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
      checkbox.setBackgroundTintList(null);
      checkbox.setBackgroundColor(0x80152824);
      addView(checkbox, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END));
    }

    @Override protected void onMeasure(int width, int height) {
      super.onMeasure(width, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(width), MeasureSpec.EXACTLY));
    }
  }

  private final class GridAdapter extends BaseAdapter {
    public int getCount() {
      return rows.size();
    }

    public Object getItem(int i) {
      return rows.get(i);
    }

    public long getItemId(int i) {
      return i;
    }

    public View getView(int position, View reuse, android.view.ViewGroup parent) {
      Tile card = reuse == null ? new Tile() : (Tile) reuse;
      ImageView picture = card.picture;
      JSONObject item = rows.get(position);
      String id = item.optString("id"), name = item.optString("name"), mime = item.optString("mime");
      boolean local = mode.equals("local"), checked = selected.contains(id);
      String key = mode + ":" + id + ":" + item.optString("modified") + ":" + item.optString("hash");
      String type = mime.startsWith("audio/") ? "音频" : mime.startsWith("video/") ? "视频" : "图片";
      card.kind.setText(type);
      card.caption.setText(name);
      card.caption.setVisibility(local && type.equals("图片") ? View.GONE : View.VISIBLE);
      card.checkbox.setOnCheckedChangeListener(null);
      card.checkbox.setChecked(checked);
      card.checkbox.setVisibility(selecting ? View.VISIBLE : View.GONE);
      card.checkbox.setContentDescription((checked ? "取消选择 " : "选择 ") + name);
      card.checkbox.setOnCheckedChangeListener((b, on) -> toggle(id));
      card.highlight.setVisibility(checked ? View.VISIBLE : View.GONE);
      picture.setTag(key);
      picture.setImageDrawable(null);
      picture.setContentDescription(name);
      picture.setOnClickListener(v -> openItem(item));
      picture.setOnLongClickListener(v -> {
        if (local && selected.contains(id)) return beginLocalDrag(v);
        toggle(id);
        return true;
      });
      Bitmap bitmap = cache.get(key);
      if (bitmap != null) picture.setImageBitmap(bitmap);
      else if (mode.equals("local") && !thumbs.isShutdown())
        thumbs.execute(
            () -> {
              try {
                Bitmap thumb =
                    getContentResolver()
                        .loadThumbnail(media.playable(item), new Size(256, 256), null);
                cache.put(key, thumb);
                runOnUiThread(
                    () -> {
                      if (key.equals(picture.getTag())) picture.setImageBitmap(thumb);
                    });
              } catch (Exception ignored) {
              }
            });
      return card;
    }
  }
}
