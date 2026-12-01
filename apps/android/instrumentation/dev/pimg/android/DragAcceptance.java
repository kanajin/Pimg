package dev.pimg.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import org.json.*;

/** Successful drops are real pointer gestures, not calls to the drop handler. */
public final class DragAcceptance extends AudioAcceptance {
  final String target = "00-Drag target", other = "01-Other target";
  final String longGroup = "02-很长的本地分组名称用于确认省略显示后仍能查看完整名称";
  MainActivity activity;
  JSONArray gestures = new JSONArray();

  AccessibilityNodeInfo node(AccessibilityNodeInfo n, String label) {
    if (n == null) return null;
    if (label.contentEquals(n.getText() == null ? "" : n.getText())
        || label.contentEquals(n.getContentDescription() == null ? "" : n.getContentDescription())) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo child = node(n.getChild(i), label);
      if (child != null) return child;
    }
    return null;
  }

  Rect bounds(String label) throws Exception {
    long end = SystemClock.elapsedRealtime() + 15000;
    while (SystemClock.elapsedRealtime() < end) {
      AccessibilityNodeInfo n = node(getUiAutomation().getRootInActiveWindow(), label);
      if (n != null) {
        Rect r = new Rect(); n.getBoundsInScreen(r);
        if (!r.isEmpty() && n.isVisibleToUser()) return r;
      }
      SystemClock.sleep(100);
    }
    throw new IOException("Missing visible drag UI " + label);
  }

  void pointer(long down, int action, float x, float y) {
    MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
    event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    try { if (!getUiAutomation().injectInputEvent(event, true)) throw new IllegalStateException("Pointer rejected"); }
    finally { event.recycle(); }
  }

  void longPress(String label) throws Exception {
    Rect r = bounds(label); long down = SystemClock.uptimeMillis();
    pointer(down, MotionEvent.ACTION_DOWN, r.centerX(), r.centerY());
    SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250);
    pointer(down, MotionEvent.ACTION_UP, r.centerX(), r.centerY());
    SystemClock.sleep(300);
  }

  void drag(String source, String destination, boolean cancel) throws Exception {
    Rect from = bounds(source), to = bounds(destination);
    long down = SystemClock.uptimeMillis();
    pointer(down, MotionEvent.ACTION_DOWN, from.centerX(), from.centerY());
    SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250);
    Field active = MainActivity.class.getDeclaredField("activeDrag"); active.setAccessible(true);
    Object started = active.get(activity);
    check(started != null, "real pointer long-press starts private system drag session");
    Method owned = MainActivity.class.getDeclaredMethod("ownedDrag", Object.class); owned.setAccessible(true);
    check(owned.invoke(activity, new Object[] {null}) == null && owned.invoke(activity, new Object()) == null,
        "active drag rejects forged or missing localState (direct negative guard only)");
    for (int i = 1; i <= 15; i++) {
      float f = i / 15f;
      pointer(down, MotionEvent.ACTION_MOVE, from.centerX() + (to.centerX() - from.centerX()) * f, from.centerY() + (to.centerY() - from.centerY()) * f);
      SystemClock.sleep(40);
    }
    shot(cancel ? "drag-cancel-hover" : "drag-target-hover");
    pointer(down, MotionEvent.ACTION_UP, to.centerX(), to.centerY());
    gestures.put(new JSONObject().put("source", source).put("destination", destination).put("cancel", cancel).put("from", from.toShortString()).put("to", to.toShortString()).put("pointer_move_events", 15));
    SystemClock.sleep(500);
    check(owned.invoke(activity, started) == null, "finished or canceled selection drag rejects its old localState");
  }

  void setText(String old, String value) throws Exception {
    AccessibilityNodeInfo n = node(getUiAutomation().getRootInActiveWindow(), old);
    if (n == null || !n.isEditable()) throw new IOException("Editable draft missing " + old);
    Bundle args = new Bundle(); args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
    if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw new IOException("Draft edit rejected");
    SystemClock.sleep(200);
  }

  long taskCount() throws Exception {
    return store.query("SELECT count(*) AS n FROM tasks WHERE type='copy'").get(0).getLong("n");
  }

  void waitJobs() throws Exception {
    long end = SystemClock.elapsedRealtime() + 30000;
    while (SystemClock.elapsedRealtime() < end) {
      if (store.query("SELECT id FROM tasks WHERE type='copy' AND state!='done'").isEmpty()) return;
      SystemClock.sleep(200);
    }
    throw new IOException("Copy queue did not complete: " + store.query("SELECT state,error FROM tasks WHERE type='copy'"));
  }

  void retained(String id, String originalGroup, String sha, String tags) throws Exception {
    check(store.groups(id).containsAll(List.of(originalGroup, target)), "drag appends target while retaining original group " + id);
    check(store.asset(id).getString("tags").equals(tags), "drag preserves shared tags " + id);
    copies(id, sha, "all real copies retain source bytes " + id);
  }

  @Override public void onStart() {
    try {
      context = getTargetContext(); store = new Store(context); media = new Media(context, store);
      String a = fixture("export-original.jpg", "image/jpeg"), b = fixture("export-original.jpg", "image/jpeg");
      for (String group : List.of(target, other, longGroup)) store.getWritableDatabase().execSQL("INSERT INTO groups_table VALUES (?)", new Object[] {group});
      String ga = store.groups(a).get(0), gb = store.groups(b).get(0), sha = store.asset(a).getString("hash"), tags = store.asset(a).getString("tags");
      String na = store.asset(a).getString("name"), nb = store.asset(b).getString("name");
      activity = (MainActivity) startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      bounds(na); bounds(nb); SystemClock.sleep(500);
      longPress(na);
      Rect menu = bounds("图库操作"); long tap = SystemClock.uptimeMillis();
      pointer(tap, MotionEvent.ACTION_DOWN, menu.centerX(), menu.centerY());
      pointer(tap, MotionEvent.ACTION_UP, menu.centerX(), menu.centerY());
      click("标签与分组"); waitText("audio-tag");
      longPress(nb); bounds("拖动所选 2 项");
      shot("drag-selected");
      Rect longTarget = bounds("拖入分组 " + longGroup); long show = SystemClock.uptimeMillis();
      pointer(show, MotionEvent.ACTION_DOWN, longTarget.centerX(), longTarget.centerY());
      pointer(show, MotionEvent.ACTION_UP, longTarget.centerX(), longTarget.centerY());
      waitText(longGroup); shot("drag-long-group-name"); click("知道了");
      waitText("audio-tag");
      setText("audio-tag", "audio-tag, drag-extra");
      check(new JSONArray(store.asset(a).getString("tags")).toString().contains("drag-extra"), "valid tag draft autosaves through UI");
      String invalid = "x".repeat(41); setText("audio-tag, drag-extra", invalid);
      long invalidBefore = taskCount(); longPress("拖动所选 2 项");
      check(taskCount() == invalidBefore && node(getUiAutomation().getRootInActiveWindow(), invalid) != null,
          "invalid tag draft blocks real long-press without queue or draft loss");
      bounds("拖动所选 2 项"); setText(invalid, "audio-tag");
      long before = taskCount();
      drag("拖动所选 2 项", "本机图库", true);
      check(taskCount() == before, "real canceled drag outside targets creates no task");
      drag(na, "拖入分组 " + target, false); waitJobs();
      retained(a, ga, sha, tags); retained(b, gb, sha, tags);
      check(store.query("SELECT id FROM assets WHERE id IN (?,?)", a, b).size() == 2, "same two logical material IDs after real multi-drag");
      String uri = store.query("SELECT uri FROM copies WHERE asset=? AND group_name=?", a, target).get(0).getString("uri");
      drag("拖动所选 2 项", "拖入分组 " + target, false); waitJobs();
      check(store.query("SELECT uri FROM copies WHERE asset=? AND group_name=?", a, target).get(0).getString("uri").equals(uri), "repeated actual drop reuses existing target URI");
      retained(a, ga, sha, tags); retained(b, gb, sha, tags);
      shot("drag-complete");

      // Direct negative/transaction checks are explicitly separate from pointer evidence.
      Method owned = MainActivity.class.getDeclaredMethod("ownedDrag", Object.class); owned.setAccessible(true);
      check(owned.invoke(activity, new Object[] {null}) == null && owned.invoke(activity, new Object()) == null,
          "direct negative guard rejects absent or forged localState (not external-app pointer proof)");
      before = taskCount();
      rejects(() -> store.enqueueCopies(List.of(a, "missing-material"), other, true), "mixed valid/missing batch rejects");
      check(taskCount() == before, "failed batch leaves no partial queue rows");
      store.enqueue("copy", a, "", new JSONObject().put("group", other));
      store.enqueueCopies(List.of(a, b), other, true);
      check(store.query("SELECT id FROM tasks WHERE type='copy' AND state!='done' AND json_extract(payload,'$.group')=?", other).size() == 2,
          "existing pending task plus new batch member commit together without duplicate or nested rollback");
      TransferService.scheduleLocal(context); waitJobs();
      check(store.groups(a).contains(other) && store.groups(b).contains(other), "normal local JobService completes merged queue");
      long total = taskCount();
      store.getWritableDatabase().execSQL("DELETE FROM groups_table WHERE name=?", new Object[] {longGroup});
      rejects(() -> store.enqueueCopies(List.of(a), longGroup, true), "target deleted after selection fails without recreating it (direct state check)");
      check(taskCount() == total, "missing target leaves queue unchanged");
      try (OutputStream out = new FileOutputStream(new File(context.getExternalFilesDir(null), "drag-gestures.json"))) { out.write(gestures.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
      runOnMainSync(activity::finish);
      output("PASS " + checks + " local drag assertions");
    } catch (Throwable failure) {
      try { shot("drag-failure"); } catch (Exception ignored) {}
      Bundle result = new Bundle(); result.putString("stream", "FAIL " + android.util.Log.getStackTraceString(failure)); finish(Activity.RESULT_CANCELED, result);
    }
  }
}
