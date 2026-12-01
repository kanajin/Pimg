package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** AAC real codec/content and durable publication checks, on isolated synthetic media only. */
public final class AudioEncodingAcceptance extends AudioAcceptance {
  void json(String name, JSONObject value) throws Exception {
    try (FileOutputStream out =
        new FileOutputStream(new File(context.getExternalFilesDir(null), name))) {
      out.write(value.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  void sentinel(File file) throws Exception {
    try (FileOutputStream out = new FileOutputStream(file)) {
      out.write(AudioEngine.header(288000L * 4));
      byte[] block = new byte[4096];
      for (int base = 0; base < 288000; base += 1024) {
        int count = Math.min(1024, 288000 - base);
        for (int i = 0; i < count; i++) {
          int n = base + i;
          for (int c = 0; c < 2; c++) {
            double t = n / 48000.0;
            double frequency = c == 0 ? 300 + 37 * t : 850 + 53 * t;
            short v = (short) (10000 * Math.sin(2 * Math.PI * frequency * t));
            int k = i * 4 + c * 2;
            block[k] = (byte) v;
            block[k + 1] = (byte) (v >> 8);
          }
        }
        out.write(block, 0, count * 4);
      }
    }
  }

  @Override
  public void onStart() {
    try {
      context = getTargetContext();
      store = new Store(context);
      media = new Media(context, store);
      edit = new AudioEdit(context, store);
      if (args != null && args.containsKey("permission")) {
        permission(args.getString("permission"));
        return;
      }
      File root = context.getExternalFilesDir(null),
          pcm = new File(root, "aac-input.wav"),
          output = new File(root, "aac-probe.m4a");
      sentinel(pcm);
      JSONObject report = AudioEncoding.encode(pcm, output);
      json("aac-probe.json", report);
      check(
          report.getLong("output_duration_ms") >= 6000
              && report.getLong("output_duration_ms") <= 6100,
          "AAC retains complete input with explicitly bounded encoder padding");
      check(
          output.length() < pcm.length() / 3,
          "AAC produces materially smaller synthetic output than PCM");
      File decoded = new File(root, "aac-android-decoded.wav");
      AudioEngine.render(
          List.of(output),
          new JSONArray().put(clip("probe", 0, report.getLong("output_duration_ms"))),
          decoded);
      check(
          AudioEngine.inspect(decoded).frames() == report.getLong("output_duration_ms") * 48,
          "Android decoder reads AAC output as real stereo PCM");
      if (args != null && args.getString("probe", "").equals("true")) {
        output("PASS platform AAC probe");
        return;
      }
      File primed = new File(root, "aac-source-android.wav");
      AudioEngine.render(
          List.of(file("mono48.m4a")), new JSONArray().put(clip("primed", 0, 3000)), primed);
      check(
          AudioEngine.inspect(primed).frames() == 144000
              && Math.abs(frequency(primed, 0, 4800, 0) - 1540) < 12,
          "AAC negative-time priming keeps exact first audible segment from zero");
      JSONArray resources = new JSONArray();
      for (int repeat = 0; repeat < 4; repeat++) {
        AudioEncoding.encode(pcm, new File(root, "aac-repeat.m4a"));
        fdSnapshot(resources, "aac-repeat-" + (repeat + 1));
        JSONObject fds = resources.getJSONObject(resources.length() - 1).getJSONObject("targets");
        for (Iterator<String> keys = fds.keys(); keys.hasNext(); ) {
          String value = fds.getString(keys.next());
          if (value.contains("aac-input.wav") || value.contains("aac-repeat.m4a"))
            throw new IOException("AAC input/output descriptor remained open: " + value);
        }
      }
      json("aac-resources.json", new JSONObject().put("snapshots", resources));
      check(
          true, "four identical AAC encodes release source and output file descriptors each time");
      final boolean[] interrupted = {false};
      Thread canceled =
          new Thread(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  AudioEncoding.encode(pcm, new File(root, "aac-cancel.m4a"));
                } catch (InterruptedIOException expected) {
                  interrupted[0] = true;
                } catch (Exception other) {
                }
              });
      canceled.start();
      canceled.join(5000);
      check(
          !canceled.isAlive() && interrupted[0],
          "AAC interruption stops pipeline without publishing");
      rejects(
          () -> AudioEncoding.cap(AudioEngine.MAX_MILLIS + 1),
          "AAC output budget refuses duration overflow");
      String wav = fixture("stereo48.wav", "audio/wav"),
          m4a = fixture("mono48.m4a", "audio/mp4"),
          mp3 = fixture("stereo44.mp3", "audio/mpeg");
      media.copy(wav, "AAC-inherit");
      media.copy(m4a, "AAC-second");
      String original = hash(store.asset(m4a).getString("uri")),
          wavHash = hash(store.asset(wav).getString("uri"));
      List<String> groups = store.groups(m4a);
      String spoof = fixture("stereo44.mp3", "audio/mpeg"),
          spoofUri = store.asset(spoof).getString("uri"),
          spoofHash = hash(spoofUri);
      ContentValues spoofMeta = new ContentValues();
      spoofMeta.put("_display_name", "aac-spoof.m4a");
      spoofMeta.put("mime_type", "audio/mp4");
      context.getContentResolver().update(Uri.parse(spoofUri), spoofMeta, null, null);
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE assets SET name='aac-spoof.m4a',mime='audio/mp4' WHERE id=?",
              new Object[] {spoof});
      rejects(
          () -> edit.prepare(new JSONArray().put(clip(spoof, 0, 500)), true, "m4a"),
          "renamed MP3 cannot masquerade as M4A even with matching MIME hint");
      check(hash(spoofUri).equals(spoofHash), "disguised unknown encoding remains byte-identical");
      cancelFailed();
      JSONArray mixed = new JSONArray().put(clip(wav, 0, 500)).put(clip(m4a, 500, 1000));
      JSONObject add = edit.prepare(mixed, false, "m4a");
      edit.run(add, false);
      String added = payload(add).getString("new_id");
      check(
          !added.equals(wav)
              && store.groups(added).equals(store.groups(wav))
              && store.asset(added).getString("tags").equals(store.asset(wav).getString("tags")),
          "M4A save-as new ID inherits all first-source groups/tags");
      check(
          store.asset(added).getString("name").endsWith(".m4a")
              && store.asset(added).getString("mime").equals("audio/mp4"),
          "M4A filename MIME and actual AAC container agree");
      copies(
          added,
          payload(add).getString("new_hash"),
          "every inherited group has identical real M4A bytes");
      check(
          hash(store.asset(wav).getString("uri")).equals(wavHash)
              && hash(store.asset(m4a).getString("uri")).equals(original),
          "compressed save-as leaves every input untouched");
      check(
          !new File(edit.directory(add.getString("id")), "rendered-pcm").exists(),
          "successful AAC encoding removes only rebuildable intermediate PCM");
      JSONArray cut = new JSONArray().put(clip(m4a, 500, 1500)).put(clip(wav, 500, 1000));
      JSONObject over = edit.prepare(cut, true, "wav");
      edit.run(over, false);
      check(
          store.groups(m4a).equals(groups)
              && store.asset(m4a).getString("tags").equals("[\"audio-tag\"]"),
          "M4A overwrite uses original format and preserves ID/groups/tags despite save-as"
              + " selector");
      copies(
          m4a,
          payload(over).getString("new_hash"),
          "M4A overwrite synchronizes every physical copy");
      edit.run(over, true);
      copies(m4a, original, "M4A rollback restores exact compressed original in every group");
      rejects(
          () -> edit.prepare(new JSONArray().put(clip(mp3, 0, 500)), true, "m4a"),
          "MP3 overwrite refuses changing encoding under existing extension");
      JSONObject partial = edit.prepare(cut, true, "m4a"), p = payload(partial);
      JSONArray targets = p.getJSONArray("targets");
      File encoded = new File(edit.directory(partial.getString("id")), "edited");
      write(targets.getJSONObject(0).getString("uri"), encoded, Long.MAX_VALUE);
      write(targets.getJSONObject(1).getString("uri"), encoded, 4096);
      p.put("phase", "writing")
          .put("writing_uri", targets.getJSONObject(1).getString("uri"))
          .put("writing_rollback", false);
      edit.save(partial.getString("id"), p, "paused", "synthetic AAC partial physical publication");
      edit.run(partial, false);
      copies(m4a, p.getString("new_hash"), "partial M4A write resumes from persisted intent");
      edit.run(partial, true);
      JSONObject db = edit.prepare(cut, true, "m4a");
      store
          .getWritableDatabase()
          .execSQL(
              "CREATE TRIGGER fail_aac BEFORE UPDATE OF hash ON assets BEGIN SELECT"
                  + " RAISE(ABORT,'injected AAC commit failure'); END");
      rejects(() -> edit.run(db, false), "AAC SQLite failure retains durable recovery");
      check(
          store.asset(m4a).getString("hash").equals(original),
          "failed AAC logical commit keeps old logical version");
      store.getWritableDatabase().execSQL("DROP TRIGGER fail_aac");
      edit.run(db, false);
      copies(
          m4a, payload(db).getString("new_hash"), "AAC SQLite retry completes all physical copies");
      edit.run(db, true);
      JSONObject rejectedMetadata = edit.prepare(cut, true, "m4a");
      AudioEdit deniedMetadata =
          new AudioEdit(context, store) {
            @Override
            void verifiedPhysical(JSONObject meta, String wanted) throws Exception {
              throw new SecurityException("synthetic system metadata update denial");
            }
          };
      rejects(
          () -> deniedMetadata.run(rejectedMetadata, false),
          "system metadata refusal keeps AAC publication retryable");
      check(
          store
              .query("SELECT state FROM tasks WHERE id=?", rejectedMetadata.getString("id"))
              .get(0)
              .getString("state")
              .equals("paused"),
          "metadata-denied AAC write keeps journal");
      edit.run(rejectedMetadata, false);
      copies(
          m4a,
          payload(rejectedMetadata).getString("new_hash"),
          "normal retry completes MIME and bytes without URI replacement");
      for (JSONObject cp : store.query("SELECT uri FROM copies WHERE asset=?", m4a))
        check(
            edit.metadata(cp.getString("uri")).getString("mime").equals("audio/mp4"),
            "verified AAC copy has correct MediaStore MIME");
      check(
          !payload(rejectedMetadata).has("writing_uri"),
          "completed metadata retry clears stale physical-write intent");
      edit.run(rejectedMetadata, true);
      JSONObject change = edit.prepare(cut, true, "m4a");
      String uri = store.asset(m4a).getString("uri");
      try (OutputStream o = context.getContentResolver().openOutputStream(Uri.parse(uri), "wa")) {
        o.write(1);
      }
      rejects(() -> edit.run(change, false), "external compressed rewrite blocks overwrite");
      check(size(uri) == file("mono48.m4a").length() + 1, "external unknown bytes retained");
      write(uri, file("mono48.m4a"), Long.MAX_VALUE);
      edit.cancel(change.getString("id"));
      AudioEditActivity activity = open(List.of(wav, m4a));
      runOnMainSync(
          () -> {
            activity.outputFormat.setSelection(1);
            activity.fields.get(0)[1].setText("0.500");
            activity.fields.get(1)[1].setText("0.500");
          });
      check(activity.status.getText().toString().length() < 50, "daily audio header stays compact");
      check(
          AudioEditActivity.friendlyName("12345678-1234-1234-1234-123456789abc-beach.wav")
              .equals("beach.wav"),
          "friendly audio title removes generated UUID prefix without renaming");
      shot("aac-editor");
      click("格式与限制");
      waitText("格式与限制");
      shot("aac-limits");
      click("关闭");
      click("另存为新素材");
      waitText("另存拼接音频？");
      shot("aac-confirm");
      click("准备保存");
      waitText("音频保存完成");
      check(
          store.asset(activity.resultId).getString("mime").equals("audio/mp4"),
          "actual shipping UI saves compressed M4A");
      shot("aac-complete");
      click("完成");
      runOnMainSync(activity::finish);
      media.scan();
      String foreign =
          store.query("SELECT id FROM assets WHERE name='aac-foreign.m4a'").get(0).getString("id");
      media.copy(foreign, "AAC-foreign-copy");
      String fu = store.asset(foreign).getString("uri"), before = hash(fu);
      AudioEditActivity external = open(List.of(foreign));
      JSONObject ft = edit.prepare(new JSONArray().put(clip(foreign, 500, 1500)), true, "m4a");
      runOnMainSync(
          () -> {
            external.taskId = ft.optString("id");
            external.authorize();
          });
      waitText("Allow");
      shot("aac-system-consent");
      click("Deny", "拒绝");
      SystemClock.sleep(300);
      check(
          hash(fu).equals(before) && store.asset(foreign).getString("hash").equals(before),
          "actual system write denial preserves foreign M4A original");
      runOnMainSync(external::authorize);
      click("Allow", "允许");
      done(ft.getString("id"));
      check(
          store.asset(foreign).getString("uri").equals(fu),
          "normal consent overwrites same external M4A URI and ID");
      copies(
          foreign,
          payload(ft).getString("new_hash"),
          "external album and managed group share AAC version after consent");
      waitText("音频保存完成");
      shot("aac-foreign-complete");
      click("完成");
      edit.run(ft, true);
      check(hash(fu).equals(before), "external M4A full old bytes restore exactly");
      runOnMainSync(external::finish);
      check(
          store.query("SELECT id FROM tasks WHERE type='audio_edit' AND state!='done'").isEmpty(),
          "AAC tested recovery leaves library unfrozen");
      output("PASS " + checks + " compressed audio assertions");
    } catch (Throwable e) {
      try {
        shot("aac-failure");
      } catch (Exception ignored) {
      }
      Bundle b = new Bundle();
      b.putString(
          "stream",
          "FAIL " + android.util.Log.getStackTraceString(e) + "\npaused=" + diagnostics());
      finish(Activity.RESULT_CANCELED, b);
    }
  }

  String diagnostics() {
    try {
      return store.query("SELECT error,payload FROM tasks WHERE state!='done'").toString();
    } catch (Exception e) {
      return e.toString();
    }
  }

  @Override
  void permission(String phase) throws Exception {
    if (phase.equals("prepare")) {
      String id =
          store.query("SELECT id FROM assets WHERE name='aac-foreign.m4a'").get(0).getString("id");
      JSONObject task = edit.prepare(new JSONArray().put(clip(id, 0, 500)), true, "m4a");
      context
          .getSharedPreferences("aac-test", 0)
          .edit()
          .putString("task", task.getString("id"))
          .commit();
      output("PASS AAC permission prepare");
    } else {
      String tid = context.getSharedPreferences("aac-test", 0).getString("task", "");
      JSONObject task = store.query("SELECT * FROM tasks WHERE id=?", tid).get(0);
      if (phase.equals("denied")) {
        rejects(() -> edit.run(task, false), "real read revocation blocks AAC overwrite");
        check(
            store
                .query("SELECT state FROM tasks WHERE id=?", tid)
                .get(0)
                .getString("state")
                .equals("paused"),
            "AAC revoked task remains recoverable");
        output("PASS AAC permission denied");
      } else {
        edit.cancel(tid);
        check(
            store
                .query("SELECT state FROM tasks WHERE id=?", tid)
                .get(0)
                .getString("state")
                .equals("done"),
            "AAC regrant allows safe cancel");
        output("PASS AAC permission recovered");
      }
    }
  }
}
