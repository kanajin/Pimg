package dev.pimg.android;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.util.*;
import org.json.*;

/** Exercises the shipping 0.10 history/export entry through the actual Android document picker. */
public final class VideoExportAcceptance extends AudioAcceptance {
  VideoEdit video;
  String taskId, originalHash, editedHash, journal, asset;
  File backup;

  AccessibilityNodeInfo contains(AccessibilityNodeInfo node, String label) {
    if (node == null) return null;
    if ((node.getText() != null && node.getText().toString().contains(label))
        || (node.getContentDescription() != null && node.getContentDescription().toString().contains(label))) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo found = contains(node.getChild(i), label);
      if (found != null) return found;
    }
    return null;
  }

  void clickContains(String... labels) throws Exception {
    long end = SystemClock.elapsedRealtime() + 12000;
    while (SystemClock.elapsedRealtime() < end) {
      for (String label : labels) {
        AccessibilityNodeInfo node = contains(getUiAutomation().getRootInActiveWindow(), label);
        if (node != null) {
          while (!node.isClickable() && node.getParent() != null) node = node.getParent();
          if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        }
      }
      SystemClock.sleep(100);
    }
    throw new IOException("Missing actual picker control " + Arrays.toString(labels));
  }

  void filename(String value) throws Exception {
    AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
    if (!setEditable(root, value)) throw new IOException("Actual SAF filename field missing");
  }

  boolean setEditable(AccessibilityNodeInfo node, String value) {
    if (node == null) return false;
    if (node.isEditable()) {
      Bundle args = new Bundle();
      args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
      return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }
    for (int i = 0; i < node.getChildCount(); i++) if (setEditable(node.getChild(i), value)) return true;
    return false;
  }

  void destination(String root) throws Exception {
    clickContains("Show roots", "显示根目录", "显示位置");
    clickContains(root);
    waitText("Save");
  }

  void historyExport(String originalName) throws Exception {
    click("恢复 / 旧版");
    clickContains(originalName);
    click("导出原始备份");
    waitText("Save");
  }

  void unchanged(String stage) throws Exception {
    check(video.fileHash(backup).equals(originalHash), stage + " preserves raw backup SHA");
    JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0);
    check(task.getString("payload").equals(journal) && task.getString("state").equals("done"), stage + " preserves reusable history record");
    copies(asset, editedHash, stage + " leaves current public media version unchanged");
  }

  @Override public void onStart() {
    try {
      context = getTargetContext(); store = new Store(context); media = new Media(context, store); video = new VideoEdit(context, store);
      asset = fixture("export-original.mp4", "video/mp4");
      String originalName = store.asset(asset).getString("name");
      originalHash = video.fileHash(file("export-original.mp4"));
      JSONObject range = clip(asset, 0, 500).put("x", 0).put("y", 0).put("width", 128).put("height", 96);
      JSONObject task = video.prepare(new JSONArray().put(range), true, 128, 96, 0, false);
      video.run(task, false); taskId = task.getString("id");
      task = store.query("SELECT * FROM tasks WHERE id=?", taskId).get(0);
      journal = task.getString("payload"); editedHash = store.asset(asset).getString("hash");
      backup = new File(video.directory(taskId), "original");
      check(!editedHash.equals(originalHash) && video.fileHash(backup).equals(originalHash), "completed real video overwrite retains distinct exact original backup");
      VideoEditActivity activity = (VideoEditActivity) startActivitySync(new Intent(context, VideoEditActivity.class).putStringArrayListExtra("ids", new ArrayList<>(List.of(asset))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      long end = SystemClock.elapsedRealtime() + 20000;
      while (SystemClock.elapsedRealtime() < end && (activity.fields.isEmpty() || activity.busy)) SystemClock.sleep(100);
      check(!activity.fields.isEmpty() && !activity.busy, "shipping video editor is ready before history export");
      historyExport(originalName);
      destination("Downloads"); filename("pimg-canceled-export.mp4"); shot("video-export-cancel-picker");
      sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
      waitText("恢复 / 旧版"); unchanged("actual system picker cancel");
      shot("video-export-canceled");
      historyExport(originalName); destination(ExportFailureProvider.LABEL);
      filename("pimg-failed-export.mp4"); shot("video-export-failure-picker"); click("SAVE", "Save");
      waitText("视频编辑未完成"); shot("video-export-failed");
      Uri failed = DocumentsContract.buildDocumentUri(ExportFailureProvider.AUTHORITY, ExportFailureProvider.DOCUMENT);
      try (Cursor row = context.getContentResolver().query(failed, new String[] {DocumentsContract.Document.COLUMN_SUMMARY}, null, null, null)) {
        check(row != null && row.moveToFirst() && row.getString(0).equals("synthetic write failures=1"), "real SAF-authorized provider refused one write after document creation");
      }
      unchanged("actual synthetic provider failure"); click("知道了");
      historyExport(originalName); destination("Downloads"); filename("pimg-video-original-export.mp4");
      shot("video-export-success-picker"); click("SAVE", "Save");
      waitText("完整原始视频备份已导出并通过SHA校验");
      unchanged("successful retry through system Downloads");
      shot("video-export-complete");
      JSONObject result = new JSONObject().put("original_sha256", originalHash).put("original_bytes", file("export-original.mp4").length()).put("edited_sha256", editedHash).put("task_id", taskId).put("export_name", "pimg-video-original-export.mp4").put("cancel_name", "pimg-canceled-export.mp4").put("failure_kind", "test-only DocumentsProvider openDocument refusal via actual SAF picker");
      try (OutputStream out = new FileOutputStream(new File(context.getExternalFilesDir(null), "video-export-result.json"))) { out.write(result.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
      runOnMainSync(activity::finish);
      output("PASS " + checks + " video SAF export assertions");
    } catch (Throwable failure) {
      try { shot("video-export-failure"); } catch (Exception ignored) {}
      Bundle result = new Bundle(); result.putString("stream", "FAIL " + android.util.Log.getStackTraceString(failure)); finish(Activity.RESULT_CANCELED, result);
    }
  }
}
