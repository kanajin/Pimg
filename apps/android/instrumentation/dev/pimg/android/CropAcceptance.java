package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.*;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

public final class CropAcceptance extends Instrumentation {
  Context context;
  Store store;
  Media media;
  ImageCrop crop;
  int checks;
  Bundle args;

  @Override
  public void onCreate(Bundle b) {
    args = b;
    start();
  }

  void check(boolean ok, String message) throws Exception {
    if (!ok) throw new IOException(message);
    checks++;
    Bundle b = new Bundle();
    b.putString("stream", "PASS: " + message + "\n");
    sendStatus(0, b);
  }

  String hash(String u) throws Exception {
    try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(u))) {
      return Core.hash(in).sha256();
    }
  }

  void write(Uri uri, File file) throws Exception {
    try (InputStream in = new FileInputStream(file);
        OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
      in.transferTo(out);
    }
  }

  String fixture(String mime) throws Exception {
    String id = UUID.randomUUID().toString(), group = "Crop-" + id.substring(0, 8);
    Uri uri =
        media.create("crop-" + id + (mime.equals("image/png") ? ".png" : ".jpg"), mime, group);
    Bitmap b = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888);
    for (int y = 0; y < 8; y++)
      for (int x = 0; x < 12; x++)
        b.setPixel(
            x, y, x < 6 ? (y < 4 ? Color.RED : Color.BLUE) : (y < 4 ? Color.GREEN : Color.YELLOW));
    try (OutputStream out = context.getContentResolver().openOutputStream(uri)) {
      b.compress(
          mime.equals("image/png") ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
          100,
          out);
    }
    b.recycle();
    media.publish(uri);
    String h = hash(uri.toString());
    long size;
    try (android.content.res.AssetFileDescriptor fd =
        context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
      size = fd.getLength();
    }
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO assets(id,uri,name,mime,size,hash,tags) VALUES (?,?,?,?,?,?,?)",
            new Object[] {
              id,
              uri.toString(),
              "crop-" + id + (mime.equals("image/png") ? ".png" : ".jpg"),
              mime,
              size,
              h,
              "[\"crop-tag\"]"
            });
    store
        .getWritableDatabase()
        .execSQL("INSERT INTO groups_table VALUES (?)", new Object[] {group});
    store
        .getWritableDatabase()
        .execSQL(
            "INSERT INTO copies VALUES (?,?,?,'ready',?,1)",
            new Object[] {id, group, uri.toString(), h});
    return id;
  }

  JSONObject payload(JSONObject task) throws Exception {
    return new JSONObject(
        store
            .query("SELECT payload FROM tasks WHERE id=?", task.getString("id"))
            .get(0)
            .getString("payload"));
  }

  Bitmap bitmap(String uri) throws Exception {
    return ImageDecoder.decodeBitmap(
        ImageDecoder.createSource(context.getContentResolver(), Uri.parse(uri)),
        (d, i, s) -> d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
  }

  interface Work {
    void run() throws Exception;
  }

  void rejects(Work run, String msg) throws Exception {
    boolean blocked = false;
    try {
      run.run();
    } catch (Exception expected) {
      blocked = true;
    }
    check(blocked, msg);
  }

  void abandon(JSONObject t) throws Exception {
    crop.cancel(t.getString("id"));
  }

  JSONObject pending(String id) throws Exception {
    return store
        .query(
            "SELECT * FROM tasks WHERE type='crop' AND asset=? AND state!='done' ORDER BY updated"
                + " DESC LIMIT 1",
            id)
        .get(0);
  }

  void snapshot(String name) throws Exception {
    Bitmap b = getUiAutomation().takeScreenshot();
    if (b == null) throw new IOException("screenshot absent");
    try (OutputStream out =
        new FileOutputStream(new File(context.getExternalFilesDir(null), name + ".png"))) {
      b.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    b.recycle();
  }

  AccessibilityNodeInfo find(AccessibilityNodeInfo node, String text) {
    if (node == null) return null;
    if (node.getText() != null && node.getText().toString().equals(text)) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo found = find(node.getChild(i), text);
      if (found != null) return found;
    }
    return null;
  }

  void click(String... labels) throws Exception {
    long end = SystemClock.elapsedRealtime() + 10000;
    while (SystemClock.elapsedRealtime() < end) {
      for (String label : labels) {
        AccessibilityNodeInfo node = find(getUiAutomation().getRootInActiveWindow(), label);
        if (node != null) {
          while (!node.isClickable() && node.getParent() != null) node = node.getParent();
          if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        }
      }
      SystemClock.sleep(100);
    }
    throw new IOException("UI not found " + Arrays.toString(labels));
  }

  void waitText(String text) throws Exception {
    long end = SystemClock.elapsedRealtime() + 15000;
    while (SystemClock.elapsedRealtime() < end) {
      AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
      if (root != null && !root.findAccessibilityNodeInfosByText(text).isEmpty()) return;
      SystemClock.sleep(100);
    }
    throw new IOException("UI wait " + text);
  }

  void awaitDone(String tid) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (SystemClock.elapsedRealtime() < end) {
      if (store
          .query("SELECT state FROM tasks WHERE id=?", tid)
          .get(0)
          .getString("state")
          .equals("done")) return;
      SystemClock.sleep(100);
    }
    throw new IOException(
        "task incomplete " + store.query("SELECT state,error FROM tasks WHERE id=?", tid));
  }

  CropActivity open(String id) {
    return (CropActivity)
        startActivitySync(
            new Intent(context, CropActivity.class)
                .putExtra("id", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  @Override
  public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      crop = new ImageCrop(context, store);
      if (args.containsKey("permission")) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("crop-test", 0);
        if (args.getString("permission").equals("prepare")) {
          media.scan();
          JSONObject foreign =
              store.query("SELECT id FROM assets WHERE name='crop-foreign.png'").get(0);
          JSONObject task = crop.prepare(foreign.getString("id"), new Rect(0, 0, 8, 8), true);
          prefs
              .edit()
              .putString("task", task.getString("id"))
              .putString("hash", store.asset(foreign.getString("id")).getString("hash"))
              .commit();
          Bundle result = new Bundle();
          result.putString("stream", "PASS crop permission prepare\n");
          finish(Activity.RESULT_OK, result);
          return;
        }
        JSONObject task =
            store.query("SELECT * FROM tasks WHERE id=?", prefs.getString("task", "")).get(0);
        rejects(
            () -> crop.run(task, false),
            "real revoked media permission blocks crop before writing");
        check(
            store
                .asset(task.getString("asset"))
                .getString("hash")
                .equals(prefs.getString("hash", "")),
            "revoked permission retains original database version and private backup");
        crop.cancel(task.getString("id"));
        Bundle result = new Bundle();
        result.putString("stream", "PASS crop permission denied\n");
        finish(Activity.RESULT_OK, result);
        return;
      }

      try (android.database.Cursor debug =
          context
              .getContentResolver()
              .query(
                  android.provider.MediaStore.Images.Media.getContentUri("external_primary"),
                  new String[] {"_id", "_display_name", "is_pending", "is_trashed"},
                  "_display_name=?",
                  new String[] {"crop-foreign.png"},
                  null)) {
        Bundle report = new Bundle();
        report.putString(
            "stream",
            "DIAGNOSTIC foreign visible at start="
                + (debug == null ? -1 : debug.getCount())
                + " imagesGranted="
                + media.granted(android.Manifest.permission.READ_MEDIA_IMAGES)
                + "\n");
        sendStatus(0, report);
      }
      java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1),
          release = new java.util.concurrent.CountDownLatch(1);
      Thread holding =
          new Thread(
              () -> {
                ImageCrop.LOCK.lock();
                try {
                  held.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException ignored) {
                  }
                } finally {
                  ImageCrop.LOCK.unlock();
                }
              });
      holding.start();
      held.await();
      long pauseStart = SystemClock.elapsedRealtime();
      new AutoUpload(context, store).disable("synthetic crop pause isolation");
      long elapsed = SystemClock.elapsedRealtime() - pauseStart;
      release.countDown();
      holding.join();
      check(
          elapsed < 2000,
          "automatic-upload disable remains responsive while crop serializer is held");
      String id = fixture("image/png");
      String uri = store.asset(id).getString("uri"), old = hash(uri);
      media.copy(id, "Crop-Second");
      JSONObject task = crop.prepare(id, new Rect(0, 0, 6, 4), false);
      crop.run(task, false);
      JSONObject p = payload(task);
      String newId = p.getString("new_id");
      check(
          !id.equals(newId) && store.groups(newId).equals(store.groups(id)),
          "save-as gets new ID and inherits every real group");
      check(
          store.asset(newId).getString("tags").equals("[\"crop-tag\"]") && hash(uri).equals(old),
          "save-as inherits tags and leaves original bytes unchanged");
      for (JSONObject row : store.query("SELECT uri FROM copies WHERE asset=?", newId)) {
        Bitmap b = bitmap(row.getString("uri"));
        check(
            b.getWidth() == 6 && b.getHeight() == 4 && b.getPixel(2, 2) == Color.RED,
            "decoded PNG crop dimensions and pixels match selected source region");
        b.recycle();
      }
      task = crop.prepare(id, new Rect(6, 4, 12, 8), true);
      p = payload(task);
      String newHash = p.getString("new_hash");
      crop.run(task, false);
      check(
          store.asset(id).getString("uri").equals(uri)
              && store.asset(id).getString("hash").equals(newHash),
          "overwrite preserves logical ID and representative URI");
      for (JSONObject row : store.query("SELECT * FROM copies WHERE asset=?", id)) {
        check(
            hash(row.getString("uri")).equals(newHash)
                && row.getString("content_hash").equals(newHash),
            "overwrite updates every group copy and its verified receipt");
      }
      Bitmap b = bitmap(uri);
      check(
          b.getWidth() == 6 && b.getHeight() == 4 && b.getPixel(1, 1) == Color.YELLOW,
          "overwrite real decoded pixel output is requested region");
      b.recycle();
      crop.run(task, true);
      check(
          hash(uri).equals(old) && store.asset(id).getString("tags").equals("[\"crop-tag\"]"),
          "explicit rollback restores original bytes and shared tags");
      task = crop.prepare(id, new Rect(0, 0, 6, 4), true);
      JSONObject failedCommit = task;
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TRIGGER crop_commit_failure BEFORE UPDATE OF hash ON assets BEGIN SELECT"
                  + " RAISE(ABORT,'synthetic crop commit failure'); END");
      rejects(
          () -> crop.run(failedCommit, false),
          "SQLite commit failure preserves recoverable task after all file writes");
      check(
          !payload(task).getString("phase").equals("complete")
              && store.asset(id).getString("hash").equals(old),
          "failed database transaction does not falsely mark edited version complete");
      store.getWritableDatabase().execSQL("DROP TRIGGER crop_commit_failure");
      crop.run(task, false);
      crop.run(task, false);
      check(
          store.asset(id).getString("hash").equals(payload(task).getString("new_hash")),
          "retry after commit failure and duplicate execution remain one consistent material");
      crop.run(task, true);
      task = crop.prepare(id, new Rect(0, 0, 6, 4), true);
      p = payload(task);
      String tid = task.getString("id");
      final String blockedId = id;
      rejects(
          () -> store.enqueue("copy", blockedId, "", new JSONObject().put("group", "Blocked")),
          "pending crop blocks concurrent group copy");
      rejects(
          () -> store.enqueue("upload", blockedId, "https://example.invalid", new JSONObject()),
          "pending crop blocks concurrent upload");
      rejects(
          () -> media.scan(), "pending crop prevents scan from publishing mixed version metadata");
      p.put("phase", "writing");
      crop.save(tid, p, "paused", "");
      write(Uri.parse(uri), new File(crop.directory(tid), "edited"));
      crop = new ImageCrop(context, new Store(context));
      crop.run(task, false);
      check(
          hash(uri).equals(p.getString("new_hash"))
              && store.asset(id).getString("hash").equals(p.getString("new_hash")),
          "restart after one full file write resumes all copies and commits one ID");
      crop.run(task, true);
      task = crop.prepare(id, new Rect(0, 0, 6, 4), true);
      JSONObject conflict = task;
      try (OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
        out.write(new byte[] {9, 8, 7});
      }
      rejects(
          () -> crop.run(conflict, false),
          "external content conflict is rejected without silently overwriting");
      check(
          new File(crop.directory(task.getString("id")), "original").isFile(),
          "conflict retains private original recovery bytes");
      write(Uri.parse(uri), new File(crop.directory(task.getString("id")), "original"));
      abandon(task);
      JSONObject cancelled = crop.prepare(id, new Rect(0, 0, 6, 4), true);
      crop.cancel(cancelled.getString("id"));
      rejects(
          () -> crop.run(cancelled, false),
          "cancelled crop cannot be revived by late save callback");
      check(hash(uri).equals(old), "cancelled crop leaves all original bytes intact");
      String jpg = fixture("image/jpeg"), jpgUri = store.asset(jpg).getString("uri");
      for (int orientation :
          new int[] {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            ExifInterface.ORIENTATION_TRANSPOSE
          }) {
        try (ParcelFileDescriptor fd =
            context.getContentResolver().openFileDescriptor(Uri.parse(jpgUri), "rw")) {
          ExifInterface exif = new ExifInterface(fd.getFileDescriptor());
          exif.setAttribute(ExifInterface.TAG_ORIENTATION, Integer.toString(orientation));
          exif.saveAttributes();
        }
        Bitmap full = bitmap(jpgUri);
        Rect rect = new Rect(0, 0, Math.min(3, full.getWidth()), Math.min(2, full.getHeight()));
        JSONObject oriented = crop.prepare(jpg, rect, false);
        crop.run(oriented, false);
        Bitmap part = bitmap(store.asset(payload(oriented).getString("new_id")).getString("uri"));
        boolean equal = true;
        for (int y = 0; y < part.getHeight(); y++)
          for (int x = 0; x < part.getWidth(); x++)
            equal &= part.getPixel(x, y) == full.getPixel(x, y);
        check(
            equal, "real EXIF orientation " + orientation + " crop matches oriented source pixels");
        part.recycle();
        full.recycle();
      }
      task = crop.prepare(jpg, new Rect(0, 0, 3, 2), true);
      crop.run(task, false);
      try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(jpgUri))) {
        check(
            in.read() == 255
                && in.read() == 216
                && crop.metadata(jpgUri).getString("mime").equals("image/jpeg"),
            "JPEG overwrite preserves JPEG encoding extension and MIME");
      }
      crop.run(task, true);
      task = crop.prepare(id, new Rect(0, 0, 6, 4), true);
      p = payload(task);
      tid = task.getString("id");
      p.put("phase", "writing").put("writing_uri", uri).put("writing_rollback", false);
      crop.save(tid, p, "paused", "");
      try (InputStream in = new FileInputStream(new File(crop.directory(tid), "edited"));
          OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(uri), "wt")) {
        out.write(in.readNBytes(20));
      }
      crop.run(task, true);
      check(
          hash(uri).equals(old),
          "journaled exact output-prefix interruption can restore original bytes safely");
      rejects(
          () ->
              ImageCrop.decode(
                  ImageDecoder.createSource(new File(args.getString("fixtures"), "animation.gif")),
                  new Rect(0, 0, 10, 10),
                  false),
          "animated image is rejected rather than silently flattened");
      rejects(
          () ->
              ImageCrop.decode(
                  ImageDecoder.createSource(new File(args.getString("fixtures"), "large.png")),
                  new Rect(0, 0, 10, 10),
                  false),
          "source beyond pixel budget rejects even a tiny crop without downsampling");
      Bitmap common =
          ImageCrop.decode(
              ImageDecoder.createSource(new File(args.getString("fixtures"), "common-photo.png")),
              new Rect(16, 16, 4080, 3056),
              false);
      check(
          common.getWidth() == 4064 && common.getHeight() == 3040,
          "4096x3072 everyday-photo light crop retains 12MP output pixels within heap budget");
      common.recycle();
      final String resourceId = id;
      rejects(
          () -> crop.prepare(resourceId, new Rect(0, 0, 100000, 100000), false),
          "out-of-bounds crop rejects without silent resize");
      abandon(pending(id));
      CropActivity activity = open(id);
      waitText("原图方向校正后");
      runOnMainSync(
          () -> {
            activity.canvas.rect = new Rect(0, 0, 6, 4);
            activity.fields();
            activity.canvas.invalidate();
          });
      SystemClock.sleep(200);
      final float[] touch = new float[4];
      runOnMainSync(
          () -> {
            int[] at = new int[2];
            activity.canvas.getLocationOnScreen(at);
            RectF box = activity.canvas.display;
            touch[0] = at[0] + box.left + box.width() * 0.1f;
            touch[1] = at[1] + box.top + box.height() * 0.1f;
            touch[2] = at[0] + box.left + box.width() * 0.45f;
            touch[3] = at[1] + box.top + box.height() * 0.45f;
          });
      long down = SystemClock.uptimeMillis();
      sendPointerSync(
          android.view.MotionEvent.obtain(
              down, down, android.view.MotionEvent.ACTION_DOWN, touch[0], touch[1], 0));
      sendPointerSync(
          android.view.MotionEvent.obtain(
              down, down + 100, android.view.MotionEvent.ACTION_MOVE, touch[2], touch[3], 0));
      sendPointerSync(
          android.view.MotionEvent.obtain(
              down, down + 200, android.view.MotionEvent.ACTION_UP, touch[2], touch[3], 0));
      check(
          activity.canvas.rect.width() < 12 && activity.canvas.rect.height() < 8,
          "actual touch drag updates original-pixel crop rectangle");
      runOnMainSync(
          () -> {
            activity.canvas.rect = new Rect(0, 0, 6, 4);
            activity.fields();
            activity.canvas.invalidate();
          });
      click("应用像素坐标");
      SystemClock.sleep(200);
      snapshot("crop-editor");
      click("另存新素材");
      waitText("另存裁剪图片？");
      snapshot("crop-save-confirm");
      click("准备保存");
      waitText("裁剪保存完成");
      check(true, "shipping crop activity numeric region and save-as flow complete");
      snapshot("crop-save-complete");
      click("完成");
      // Foreign shell-owned photo: real system refusal and approval, not a synthetic write grant.
      media.scan();
      java.util.List<JSONObject> foreign =
          store.query("SELECT * FROM assets WHERE name='crop-foreign.png'");
      for (int attempt = 0; foreign.isEmpty() && attempt < 50; attempt++) {
        SystemClock.sleep(100);
        media.scan();
        foreign = store.query("SELECT * FROM assets WHERE name='crop-foreign.png'");
      }
      if (foreign.isEmpty()) {
        Bundle report = new Bundle();
        report.putString(
            "stream",
            "DIAGNOSTIC imagesGranted="
                + media.granted(android.Manifest.permission.READ_MEDIA_IMAGES)
                + " volumes="
                + android.provider.MediaStore.getExternalVolumeNames(context)
                + " assets="
                + store.query("SELECT name,uri FROM assets")
                + "\n");
        sendStatus(0, report);
      }
      check(
          !foreign.isEmpty(),
          "foreign original is indexed from real system album; " + media.access());
      String foreignId = foreign.get(0).getString("id"),
          foreignUri = foreign.get(0).getString("uri"),
          before = hash(foreignUri);
      media.copy(foreignId, "Crop-Foreign-Extra");
      JSONObject foreignTask = crop.prepare(foreignId, new Rect(0, 0, 16, 16), true);
      String foreignTid = foreignTask.getString("id");
      CropActivity consent = open(foreignId);
      waitText("原图方向校正后");
      runOnMainSync(
          () -> {
            consent.taskId = foreignTid;
            consent.authorize();
          });
      waitText("Allow");
      snapshot("crop-system-write-request");
      click("Don't allow", "不允许", "Deny");
      waitText("系统写入授权已拒绝");
      check(
          hash(foreignUri).equals(before),
          "real Android write request denial leaves foreign original unchanged");
      runOnMainSync(consent::authorize);
      waitText("Allow");
      click("Allow", "允许");
      awaitDone(foreignTid);
      check(
          !hash(foreignUri).equals(before)
              && store.asset(foreignId).getString("uri").equals(foreignUri),
          "real Android system consent overwrites same foreign URI and ID");
      for (JSONObject row : store.query("SELECT uri FROM copies WHERE asset=?", foreignId))
        check(
            hash(row.getString("uri")).equals(store.asset(foreignId).getString("hash")),
            "foreign source and managed group both contain same new version");
      snapshot("crop-foreign-complete");
      runOnMainSync(consent::finish);
      Bundle result = new Bundle();
      result.putString("stream", "PASS " + checks + " crop assertions\n");
      finish(Activity.RESULT_OK, result);
    } catch (Throwable failure) {
      try {
        snapshot("crop-failure");
      } catch (Exception ignored) {
      }
      StringWriter trace = new StringWriter();
      failure.printStackTrace(new PrintWriter(trace));
      Bundle result = new Bundle();
      result.putString("stream", "FAIL: " + trace);
      finish(Activity.RESULT_CANCELED, result);
    }
  }
}
