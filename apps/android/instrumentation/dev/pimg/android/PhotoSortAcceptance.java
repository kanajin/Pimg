package dev.pimg.android;

import android.app.Activity;
import android.app.UiAutomation;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.IOException;
import java.util.List;

/** Run in a disposable image-authorized gallery with portrait.jpg and landscape.jpg fixtures. */
public final class PhotoSortAcceptance extends AudioAcceptance {
  @Override AccessibilityNodeInfo find(AccessibilityNodeInfo node, String label) {
    if (node != null && label.contentEquals(node.getContentDescription() == null ? "" : node.getContentDescription()))
      return node;
    return super.find(node, label);
  }

  private AccessibilityNodeInfo visible(String label) throws Exception {
    long end = SystemClock.elapsedRealtime() + 12000;
    while (SystemClock.elapsedRealtime() < end) {
      AccessibilityNodeInfo node = find(getUiAutomation().getRootInActiveWindow(), label);
      if (node != null && node.isVisibleToUser()) return node;
      SystemClock.sleep(80);
    }
    throw new IOException("Missing action " + label);
  }

  private Rect bounds(String label) throws Exception {
    Rect rect = new Rect();
    visible(label).getBoundsInScreen(rect);
    return rect;
  }

  private void input(String command) throws Exception {
    try (var stream = new ParcelFileDescriptor.AutoCloseInputStream(
        getUiAutomation().executeShellCommand("input " + command))) {
      stream.readAllBytes();
    }
  }

  private void swipe(boolean forward) throws Exception {
    visible("新建分组");
    getUiAutomation().waitForIdle(200, 5000);
    Rect area = bounds("隐藏整理工具");
    int left = area.left + area.width() / 4, right = area.right - area.width() / 4;
    int from = forward ? right : left, to = forward ? left : right;
    long down = SystemClock.uptimeMillis();
    pointer(down, MotionEvent.ACTION_DOWN, from, area.centerY());
    for (int step = 1; step <= 12; step++) {
      SystemClock.sleep(20);
      pointer(down, MotionEvent.ACTION_MOVE, from + (to - from) * step / 12f, area.centerY());
    }
    pointer(down, MotionEvent.ACTION_UP, to, area.centerY());
  }

  private void pointer(long down, int action, float x, float y) throws Exception {
    MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
    event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    try {
      if (!getUiAutomation().injectInputEvent(event, true)) throw new IOException("Photo gesture rejected");
    } finally { event.recycle(); }
  }

  private void enter(String field, String value) throws Exception {
    long end = SystemClock.elapsedRealtime() + 8000;
    AccessibilityNodeInfo edit;
    do {
      edit = editable(getUiAutomation().getRootInActiveWindow(), field);
      if (edit != null) break;
      SystemClock.sleep(60);
    } while (SystemClock.elapsedRealtime() < end);
    if (edit == null) throw new IOException("Missing input " + field);
    Bundle args = new Bundle();
    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
    if (!edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw new IOException("Cannot edit " + field);
  }

  private AccessibilityNodeInfo editable(AccessibilityNodeInfo node, String hint) {
    if (node == null) return null;
    if (node.isEditable() && hint.equals(String.valueOf(node.getHintText()))) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo match = editable(node.getChild(i), hint);
      if (match != null) return match;
    }
    return null;
  }

  private void waitForGroup(String id, String group) throws Exception {
    long end = SystemClock.elapsedRealtime() + 20000;
    while (!store.groups(id).contains(group) && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100);
    check(store.groups(id).contains(group), "group copy committed for the photo that was on screen");
  }

  private void acrossGridPages() throws Exception {
    String prefix = "Page-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 74; i++) {
      Uri uri = media.create(prefix + "-" + i + ".jpg", "image/jpeg", prefix);
      write(uri.toString(), file("landscape.jpg"), Long.MAX_VALUE);
      media.publish(uri);
    }
    media.scan();
    String name;
    try (Cursor items = store.viewerIds("", prefix, false)) {
      check(items.getCount() == 74 && items.moveToPosition(72), "filtered library spans two grid pages");
      name = store.asset(items.getString(0)).getString("name");
    }
    click("搜索素材");
    enter("搜索名称或标签", prefix);
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
    click("下一页");
    click(name);
    waitText("73 / 74");
    click("上一项");
    waitText("72 / 74");
    click("下一项");
    waitText("73 / 74");
    check(true, "single tap opens the filtered item and viewer navigation crosses the grid page boundary both ways");
  }

  @Override public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      String landscape = fixture("landscape.jpg", "image/jpeg"), portrait = fixture("portrait.jpg", "image/jpeg");
      String first = store.asset(portrait).getString("name"), second = store.asset(landscape).getString("name");
      List<String> original = store.groups(portrait);
      String tags = store.asset(portrait).getString("tags");
      String failed = "01-待重试";
      store.getWritableDatabase().execSQL("INSERT OR IGNORE INTO groups_table(name) VALUES (?)", new Object[] {failed});
      store.enqueueCopies(List.of(landscape), failed, true);
      store.getWritableDatabase().execSQL(
          "UPDATE tasks SET state='failed',error='测试复制失败' WHERE type='copy' AND asset=? AND json_extract(payload,'$.group')=?",
          new Object[] {landscape, failed});
      startActivitySync(new Intent(Intent.ACTION_MAIN, null, context, MainActivity.class)
          .addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
      waitText(first);
      Rect stage = bounds("隐藏整理工具");
      Bitmap screen = getUiAutomation().takeScreenshot();
      int width = screen.getWidth(), height = screen.getHeight();
      screen.recycle();
      check(stage.width() == width && stage.height() > height * .78,
          "launcher opens a full-width photo stage " + stage.width() + "x" + stage.height() + " on " + width + "x" + height);
      swipe(true); waitText(second);
      swipe(false); waitText(first);
      check(true, "horizontal gestures move forward and back");
      input("tap " + stage.centerX() + " " + stage.centerY());
      SystemClock.sleep(400);
      Rect full = bounds("显示整理工具");
      check(full.width() == width && full.height() > stage.height(), "tap expands the stage to " + full.width() + "x" + full.height());
      getUiAutomation().setRotation(UiAutomation.ROTATION_FREEZE_90);
      SystemClock.sleep(500);
      Rect rotated = bounds("显示整理工具");
      check(rotated.width() > rotated.height(), "rotation keeps the distraction-free photo in landscape");
      input("tap " + rotated.centerX() + " " + rotated.centerY());
      waitText(first);
      getUiAutomation().setRotation(UiAutomation.ROTATION_FREEZE_0);
      SystemClock.sleep(500);
      stage = bounds("隐藏整理工具");
      input("swipe " + stage.centerX() + " " + (stage.centerY() + 150) + " "
          + stage.centerX() + " " + (stage.centerY() - 150) + " 360");
      waitText("移入本地回收站？"); click("取消"); waitText(first);
      check(store.asset(portrait).getInt("trashed") == 0, "canceling an upward swipe returns to the same photo");
      String group = "00-旅行";
      click("新建分组");
      enter("分组名称", group);
      click("加入分组"); waitText(second);
      waitForGroup(portrait, group);
      check(store.groups(portrait).containsAll(original) && store.asset(portrait).getString("tags").equals(tags),
          "one-tap filing keeps original group and tags and advances to the next photo");
      click("加入分组 " + group);
      waitForGroup(landscape, group);
      try (Cursor items = store.viewerIds("", "", true)) {
        if (items.getCount() > 2) {
          waitText("3 / " + items.getCount());
          click("上一项");
        }
      }
      check(!visible("已在分组 " + group).isEnabled(), "filed group is marked and cannot be submitted twice");
      click("加入分组 " + failed);
      waitText("测试复制失败"); click("知道了"); waitText(second);
      check(!store.groups(landscape).contains(failed), "failed copy explains the reason and stays on the same photo");
      store.getWritableDatabase().execSQL(
          "DELETE FROM tasks WHERE type='copy' AND asset=? AND json_extract(payload,'$.group')=? AND state='failed'",
          new Object[] {landscape, failed});
      click("素材操作"); click("标签与分组"); waitText("audio-tag");
      check(true, "viewer opens details for the displayed photo in the library");
      click("完成");
      acrossGridPages();
      output("PASS " + checks + " photo organizer assertions");
    } catch (Throwable failure) {
      try { shot("photo-sort-failure"); } catch (Exception ignored) {}
      Bundle result = new Bundle();
      result.putString("stream", "FAIL " + android.util.Log.getStackTraceString(failure));
      finish(Activity.RESULT_CANCELED, result);
    } finally {
      getUiAutomation().setRotation(UiAutomation.ROTATION_UNFREEZE);
    }
  }
}
