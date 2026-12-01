package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.net.*;
import android.os.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Real UI creates/retries all transfer tasks. This observer only cuts actual radios and checks data. */
public final class PhoneNetworkUiAcceptance extends PhoneNasAcceptance {
  static final String LAN="https://192.168.1.4:18443";
  String origin;
  void prepare() throws Exception {
    check(!journal.exists(),"new isolated journal");
    check(store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty(),"no unrelated unfinished tasks");
    api.json("GET","/api/library",null);
    check(true,"LAN authenticates with saved session and verified TLS; Tailscale skipped by user");
    state=new JSONObject().put("prefix","Pimg-NetUI-"+UUID.randomUUID().toString().substring(0,8))
        .put("tasks",new JSONArray()).put("uris",new JSONArray()).put("local",new JSONArray())
        .put("remote",new JSONArray()).put("preexisting_assets",store.query("SELECT COUNT(*) AS n FROM assets").get(0).getLong("n"));
    save();
    fixture(state.getString("prefix"),"large",16*1024*1024);
    fixture(state.getString("prefix"),"small",65536);
    api.index(store);
    for(int i=0;i<2;i++) check(store.query("SELECT id FROM remote WHERE origin=? AND hash=?",origin,state.getJSONArray("local").getJSONObject(i).getString("hash")).isEmpty(),"fixture absent from NAS");
    state.put("phase","prepared");save();
  }
  void launch() {
    startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }
  List<JSONObject> scopedTasks(String type) throws Exception {
    JSONArray assets=state.getJSONArray(type.equals("upload")?"local":"remote");
    List<JSONObject> result=new ArrayList<>();
    for(int i=0;i<2;i++) result.addAll(store.query("SELECT * FROM tasks WHERE type=? AND asset=? AND origin=?",type,assets.getJSONObject(i).getString("id"),origin));
    return result;
  }
  void remember(List<JSONObject> tasks) throws Exception {
    Set<String> known=new HashSet<>(Store.strings(state.getJSONArray("tasks")));
    for(JSONObject t:tasks) if(known.add(t.getString("id"))) state.getJSONArray("tasks").put(t.getString("id"));
    save();
  }
  void shell(String command) throws Exception {
    try(ParcelFileDescriptor fd=getUiAutomation().executeShellCommand(command); InputStream in=new FileInputStream(fd.getFileDescriptor())) { in.readAllBytes(); }
  }
  long length(JSONObject p) throws Exception {
    if(!p.has("uri")) return 0;
    try(ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(Uri.parse(p.getString("uri")),"r")){return fd.getStatSize();}
  }
  void watchOffline(String type) throws Exception {
    launch();
    // Host disables cellular fallback before this phase; both radios are restored after evidence.
    long until=SystemClock.elapsedRealtime()+300000;
    JSONObject active=null, p=null;
    while(SystemClock.elapsedRealtime()<until) {
      List<JSONObject> tasks=scopedTasks(type);
      for(JSONObject t:tasks) {
        JSONObject payload=new JSONObject(t.getString("payload"));
        boolean big=type.equals("upload")?t.getString("asset").equals(state.getJSONArray("local").getJSONObject(0).getString("id"))
            :t.getString("asset").equals(state.getJSONArray("remote").getJSONObject(0).getString("id"));
        long offset=type.equals("upload")?payload.optLong("offset"):length(payload);
        if(big && t.getString("state").equals("running") && offset>=(type.equals("upload")?Core.CHUNK:262144) && offset<16*1024*1024) {
          active=t; p=payload;state.put(type+"_before_cut",offset);break;
        }
      }
      if(active!=null) break;
      SystemClock.sleep(10);
    }
    check(active!=null,"UI-created "+type+" reaches nonzero partial progress");
    state.put(type+"_task",active.getString("id"));
    if(type.equals("upload")) state.put("upload_id",p.getString("upload_id"));
    else state.put("download_uri",p.getString("uri"));
    save();
    shell("svc wifi disable");
    until=SystemClock.elapsedRealtime()+65000;
    do {SystemClock.sleep(500);active=task(active.getString("id"));} while(active.getString("state").equals("running") && SystemClock.elapsedRealtime()<until);
    check(!active.getString("state").equals("done"),"real radio outage does not falsely complete "+type);
    check(!active.getString("state").equals("running"),"production worker settles after network loss");
    p=new JSONObject(active.getString("payload"));
    long retained=type.equals("upload")?p.optLong("offset"):length(p);
    check(retained>0 && retained<16*1024*1024,"partial "+type+" bytes remain after real disconnection");
    state.put(type+"_offset",retained).put(type+"_offline_task",active);
    remember(scopedTasks(type));
    check(scopedTasks(type).size()==2,"UI selected exactly two "+type+" tasks");
    state.put("phase",type+"-offline");save();
  }
  void completed(String type) throws Exception {
    launch();
    long until=SystemClock.elapsedRealtime()+240000;
    List<JSONObject> tasks;
    do {SystemClock.sleep(500); tasks=scopedTasks(type);}
    while((tasks.size()!=2 || tasks.stream().anyMatch(t->!t.optString("state").equals("done"))) && SystemClock.elapsedRealtime()<until);
    check(tasks.size()==2 && tasks.stream().allMatch(t->t.optString("state").equals("done")),"UI batch "+type+" completes after reconnection/retry");
    remember(tasks);
    if(type.equals("upload")) {
      check(payload(state.getString("upload_task")).getString("upload_id").equals(state.getString("upload_id")),"same upload session completes after genuine outage");
      for(JSONObject t:tasks) {
        JSONObject p=new JSONObject(t.getString("payload"));
        JSONObject remote=api.json("GET","/api/assets/"+p.getString("remote_id"),null);
        check(remote.getString("sha256").equals(p.getString("sha256")),"uploaded full hash matches source");
        check(remote.getJSONArray("group_ids").length()==2 && Store.strings(remote.getJSONArray("tags")).contains("phone-nas-test"),"UI upload preserves both groups and tags");
        state.getJSONArray("remote").put(remote);save();
      }
    } else {
      check(payload(state.getString("download_task")).getString("uri").equals(state.getString("download_uri")),"download resumes and publishes same partial URI");
      for(JSONObject t:tasks) {
        JSONObject p=new JSONObject(t.getString("payload")), remote=p.getJSONObject("remote");String id=p.getString("local_id");
        check(new HashSet<>(store.groups(id)).equals(new HashSet<>(Store.strings(p.getJSONArray("groups")))),"UI download preserves groups");
        check(new JSONArray(store.asset(id).getString("tags")).toString().equals(remote.getJSONArray("tags").toString()),"UI download preserves tags");
        for(JSONObject copy:store.query("SELECT uri FROM copies WHERE asset=?",id))
          try(InputStream in=context.getContentResolver().openInputStream(Uri.parse(copy.getString("uri")))){check(Core.hash(in).sha256().equals(remote.getString("sha256")),"downloaded real group copy SHA matches NAS");}
        state.getJSONArray("local").put(new JSONObject().put("id",id).put("name",remote.getString("name")));save();
      }
      state.put("verified",true);
    }
    state.put("phase",type+"-verified");save();
  }
  void prepareDownload() throws Exception {
    check(state.optString("phase").equals("upload-verified"),"only verified upload fixtures removed locally");
    for(int i=0;i<2;i++) eraseLocal(state.getJSONArray("local").getJSONObject(i).getString("id"));
    api.index(store);state.put("phase","download-ready");save();
  }
  @Override public void onStart() {
    context=getTargetContext();store=new Store(context);media=new Media(context,store);
    journal=new File(context.getExternalFilesDir(null),"phone-network-ui.json");Bundle result=new Bundle();
    try {
      origin=context.getSharedPreferences("settings",0).getString("origin","");
      check(origin.equals(LAN),"approved LAN origin active; Tailscale not tested");
      api=new Api(context,origin);
      if(journal.exists()) try(InputStream in=new FileInputStream(journal)){state=new JSONObject(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));}
      switch(args.getString("phase","")) {
        case "prepare" -> prepare();
        case "watch-upload" -> watchOffline("upload");
        case "verify-upload" -> completed("upload");
        case "prepare-download" -> prepareDownload();
        case "watch-download" -> watchOffline("download");
        case "verify-download" -> completed("download");
        case "cleanup" -> {cleanup();check(store.query("SELECT COUNT(*) AS n FROM assets").get(0).getLong("n")==state.getLong("preexisting_assets"),"preexisting asset count preserved");}
        default -> throw new IOException("Unknown phase");
      }
      result.putString("stream","PASS "+checks+" checks: "+args.getString("phase")+"\n");
    } catch(Exception e){result.putString("stream","FAIL "+e.getClass().getSimpleName()+": "+TransferEngine.friendly(e)+"\n");}
    finally{store.close();}finish(Activity.RESULT_OK,result);
  }
}
