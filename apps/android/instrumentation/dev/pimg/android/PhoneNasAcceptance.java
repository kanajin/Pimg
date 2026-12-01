package dev.pimg.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Opt-in physical NAS test. Uses the user's in-app session; never reads/logs credentials. */
public class PhoneNasAcceptance extends Instrumentation {
  Bundle args;
  Context context;
  Store store;
  Media media;
  Api api;
  JSONObject state;
  File journal;
  int checks;

  @Override public void onCreate(Bundle b) { args=b; start(); }
  void check(boolean ok, String label) throws Exception {
    if (!ok) throw new IOException(label);
    checks++;
    Bundle b=new Bundle(); b.putString("stream", "PASS: "+label+"\n"); sendStatus(0,b);
  }
  void save() throws Exception {
    try (FileOutputStream out=new FileOutputStream(journal)) {
      out.write(state.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8)); out.getFD().sync();
    }
  }
  JSONObject task(String id) throws Exception { return store.query("SELECT * FROM tasks WHERE id=?",id).get(0); }
  JSONObject payload(String id) throws Exception { return new JSONObject(task(id).getString("payload")); }
  JSONObject enqueue(String type,String id,JSONObject body) throws Exception {
    store.enqueue(type,id,api.origin,body);
    JSONObject t=store.query("SELECT * FROM tasks WHERE type=? AND asset=? AND state!='done' ORDER BY updated DESC LIMIT 1",type,id).get(0);
    state.getJSONArray("tasks").put(t.getString("id")); save(); return t;
  }
  JSONObject fixture(String prefix,String suffix,int bytes) throws Exception {
    String id=UUID.randomUUID().toString(), name=prefix+"-"+suffix+".wav";
    Uri uri=media.create(name,"audio/wav",prefix+"-A");
    state.getJSONArray("uris").put(uri.toString()); save();
    try(OutputStream out=context.getContentResolver().openOutputStream(uri,"wt")) {
      out.write(AudioEngine.header(bytes)); byte[] block=new byte[65536];
      new Random(UUID.randomUUID().getMostSignificantBits()).nextBytes(block);
      for(int at=0;at<bytes;at+=block.length) out.write(block,0,Math.min(block.length,bytes-at));
    }
    media.publish(uri);
    Core.Hashes hash;
    try(InputStream in=context.getContentResolver().openInputStream(uri)){hash=Core.hash(in);}
    store.getWritableDatabase().execSQL("INSERT INTO assets(id,uri,name,mime,size,hash,tags) VALUES (?,?,?,?,?,?,?)",
        new Object[]{id,uri.toString(),name,"audio/wav",hash.size(),hash.sha256(),"[\"phone-nas-test\"]"});
    store.getWritableDatabase().execSQL("INSERT OR IGNORE INTO groups_table VALUES (?)",new Object[]{prefix+"-A"});
    store.getWritableDatabase().execSQL("INSERT INTO copies VALUES (?,?,?,'ready',?,1)",new Object[]{id,prefix+"-A",uri.toString(),hash.sha256()});
    media.copy(id,prefix+"-B");
    JSONObject result=new JSONObject().put("id",id).put("name",name).put("hash",hash.sha256()).put("size",hash.size());
    state.getJSONArray("local").put(result); save();return result;
  }
  void startUpload() throws Exception {
    check(!journal.exists(),"new isolated NAS test journal");
    check(store.query("SELECT id FROM tasks WHERE state!='done' LIMIT 1").isEmpty(),"no unrelated active tasks are processed");
    String prefix="Pimg-Phone-NAS-"+UUID.randomUUID().toString().substring(0,8);
    state=new JSONObject().put("prefix",prefix).put("tasks",new JSONArray()).put("uris",new JSONArray()).put("local",new JSONArray()).put("remote",new JSONArray()).put("preexisting_assets",store.query("SELECT COUNT(*) AS n FROM assets").get(0).getLong("n"));save();
    api.json("GET","/api/library",null);
    check(true,"real NAS HTTPS authentication succeeds with saved in-app session");
    JSONObject big=fixture(prefix,"large",16*1024*1024);
    fixture(prefix,"small",65536);
    api.index(store);
    for(int i=0;i<2;i++) check(store.query("SELECT id FROM remote WHERE origin=? AND hash=?",api.origin,state.getJSONArray("local").getJSONObject(i).getString("hash")).isEmpty(),"synthetic material is initially missing on NAS");
    JSONObject t=enqueue("upload",big.getString("id"),new JSONObject()), p=new JSONObject();
    String tid=t.getString("id");state.put("upload_task",tid);save();
    Api interrupted=new Api(context,api.origin,()->{if(p.optLong("offset")>=Core.CHUNK) throw new InterruptedIOException("Test interruption after acknowledged chunk");});
    try {new TransferEngine(context).upload(store,media,interrupted,t,p);throw new IOException("upload was not interrupted");}
    catch(InterruptedIOException expected) {store.task(tid,"paused",p, "NAS acceptance: deliberate interruption");}
    JSONObject server=api.json("GET","/api/uploads/"+p.getString("upload_id"),null);
    check(server.getLong("offset")==Core.CHUNK && server.getString("state").equals("uploading"),"real NAS durably retains first 4MiB before process restart");
    state.put("upload_id",p.getString("upload_id")).put("upload_offset",server.getLong("offset")); save();
  }
  void resumeUpload() throws Exception {
    String tid=state.getString("upload_task");
    check(payload(tid).getString("upload_id").equals(state.getString("upload_id")),"restarted process reads same persisted upload ID");
    check(api.json("GET","/api/uploads/"+state.getString("upload_id"),null).getLong("offset")==Core.CHUNK,"NAS offset survives client process termination");
    store.getWritableDatabase().execSQL("UPDATE tasks SET state='queued' WHERE id=?",new Object[]{tid});
    JSONObject second=enqueue("upload",state.getJSONArray("local").getJSONObject(1).getString("id"),new JSONObject());
    new TransferEngine(context).runQueue(store,false);
    for(String taskId:List.of(tid,second.getString("id"))) {
      check(task(taskId).getString("state").equals("done"),"missing-material upload finishes");
      JSONObject p=payload(taskId), remote=api.json("GET","/api/assets/"+p.getString("remote_id"),null);
      state.getJSONArray("remote").put(remote);save();
      check(remote.getString("sha256").equals(p.getString("sha256")),"NAS full hash matches local source");
      check(remote.getJSONArray("group_ids").length()==2 && Store.strings(remote.getJSONArray("tags")).contains("phone-nas-test"),"local groups and tags arrive on real NAS");
    }
    check(payload(tid).getString("upload_id").equals(state.getString("upload_id")),"upload completes existing session instead of restarting at zero");
    String prefix=state.getString("prefix"), local=state.getJSONArray("local").getJSONObject(0).getString("id");
    JSONObject remote=state.getJSONArray("remote").getJSONObject(0);
    api.merge(remote.getString("id"),remote.getString("sha256"),List.of(prefix+"-NAS-only"),List.of("nas-only-tag"));
    media.copy(local,prefix+"-C");
    JSONObject repeat=enqueue("upload",local,new JSONObject());new TransferEngine(context).runQueue(store,false);
    JSONObject repeated=payload(repeat.getString("id"));
    check(task(repeat.getString("id")).getString("state").equals("done") && !repeated.has("upload_id") && repeated.getString("remote_id").equals(remote.getString("id")),"existing NAS bytes are reused without a new upload session or material ID");
    remote=api.json("GET","/api/assets/"+remote.getString("id"),null);
    check(remote.getJSONArray("group_ids").length()==4 && Store.strings(remote.getJSONArray("tags")).containsAll(List.of("phone-nas-test","nas-only-tag")),"adding local group preserves original and NAS-only groups/tags");
    state.getJSONArray("remote").put(0,remote);save();
    api.index(store);
    for(int i=0;i<2;i++) check(store.query("SELECT id FROM remote WHERE origin=? AND hash=?",api.origin,state.getJSONArray("local").getJSONObject(i).getString("hash")).size()==1,"one NAS logical material per test hash");
  }
  void eraseLocal(String id) throws Exception {
    Set<String> uris=new HashSet<>();
    uris.add(store.asset(id).getString("uri"));
    for(JSONObject cp:store.query("SELECT uri FROM copies WHERE asset=?",id)) uris.add(cp.getString("uri"));
    for(String uri:uris) {state.getJSONArray("uris").put(uri);save();context.getContentResolver().delete(Uri.parse(uri),null,null);}
    store.getWritableDatabase().execSQL("DELETE FROM copies WHERE asset=?",new Object[]{id});
    store.getWritableDatabase().execSQL("DELETE FROM assets WHERE id=?",new Object[]{id});
  }
  void pauseDownload() throws Exception {
    for(int i=0;i<2;i++) eraseLocal(state.getJSONArray("local").getJSONObject(i).getString("id"));
    JSONArray groups=api.json("GET","/api/library",null).getJSONArray("groups"), downloads=new JSONArray();
    for(int i=0;i<2;i++) {
      JSONObject remote=state.getJSONArray("remote").getJSONObject(i);JSONArray names=new JSONArray();
      for(int j=0;j<groups.length();j++) {JSONObject g=groups.getJSONObject(j);if(Store.strings(remote.getJSONArray("group_ids")).contains(g.getString("id"))) names.put(g.getString("name"));}
      check(names.length()==remote.getJSONArray("group_ids").length(),"download uses actual NAS group names");
      downloads.put(enqueue("download",remote.getString("id"),new JSONObject().put("remote",remote).put("groups",names)).getString("id"));
    }
    state.put("downloads",downloads);save();
    String tid=downloads.getString(0);long size=state.getJSONArray("remote").getJSONObject(0).getLong("size");
    Thread transfer=new Thread(()->new TransferEngine(context).runQueue(store,false));transfer.start();
    long until=SystemClock.elapsedRealtime()+45000, length=0;String uri="";
    while(transfer.isAlive() && SystemClock.elapsedRealtime()<until) {
      JSONObject p=payload(tid);uri=p.optString("uri");
      if(!uri.isEmpty()) try(ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(Uri.parse(uri),"r")){length=fd.getStatSize();}
      if(length>=262144 && length<size){transfer.interrupt();break;}
      SystemClock.sleep(5);
    }
    transfer.interrupt();transfer.join(50000);
    check(!transfer.isAlive(),"actual download worker stops after interruption");
    JSONObject p=payload(tid);uri=p.getString("uri");
    try(ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(Uri.parse(uri),"r")){length=fd.getStatSize();}
    check(length>0 && length<size && !task(tid).getString("state").equals("done"),"real partial HTTPS download is retained, not published as complete");
    store.task(tid,"paused",p,"NAS acceptance: deliberate interruption");
    // Keep the second selected download queued for the next process.
    state.put("download_uri",uri).put("download_offset",length);state.getJSONArray("uris").put(uri);save();
  }
  void resumeDownload() throws Exception {
    String tid=state.getJSONArray("downloads").getString(0), uri=state.getString("download_uri");
    try(ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(Uri.parse(uri),"r")) {
      check(fd.getStatSize()==state.getLong("download_offset"),"restarted process sees exact retained download prefix");
    }
    store.getWritableDatabase().execSQL("UPDATE tasks SET state='queued' WHERE id=?",new Object[]{tid});
    new TransferEngine(context).runQueue(store,false);
    for(int i=0;i<2;i++) {
      String taskId=state.getJSONArray("downloads").getString(i);
      check(task(taskId).getString("state").equals("done"),"selected batch download finishes");
      JSONObject p=payload(taskId),remote=state.getJSONArray("remote").getJSONObject(i);String local=p.getString("local_id");
      check(new HashSet<>(store.groups(local)).equals(new HashSet<>(Store.strings(p.getJSONArray("groups")))),"download inherits all NAS groups");
      check(new HashSet<>(Store.strings(new JSONArray(store.asset(local).getString("tags")))).equals(new HashSet<>(Store.strings(remote.getJSONArray("tags")))),"download inherits shared tags");
      for(JSONObject cp:store.query("SELECT uri FROM copies WHERE asset=?",local)) {
        try(InputStream in=context.getContentResolver().openInputStream(Uri.parse(cp.getString("uri")))) {check(Core.hash(in).sha256().equals(remote.getString("sha256")),"downloaded physical group copy has exact NAS hash");}
        state.getJSONArray("uris").put(cp.getString("uri"));
      }
      state.getJSONArray("local").put(new JSONObject().put("id",local).put("name",remote.getString("name")));save();
    }
    check(payload(tid).getString("uri").equals(uri),"Range resume publishes same partial URI; nonzero offset requires HTTP206 and exact Content-Range");
    state.put("verified",true);save();
  }
  void cleanup() throws Exception {
    check(state.optBoolean("verified"),"cleanup only follows completed scoped acceptance");
    JSONArray items=new JSONArray();
    for(int i=0;i<state.getJSONArray("remote").length();i++) {
      JSONObject old=state.getJSONArray("remote").getJSONObject(i),now=api.json("GET","/api/assets/"+old.getString("id"),null);
      check(now.getString("name").startsWith(state.getString("prefix")) && now.getString("sha256").equals(old.getString("sha256")),"cleanup identifies only this run's unchanged NAS synthetic asset");
      items.put(new JSONObject().put("id",now.getString("id")).put("version",now.getLong("version")));
    }
    state.put("nas_trash_result",api.json("POST","/api/trash",new JSONObject().put("assets",items)));save();
    for(int i=0;i<state.getJSONArray("local").length();i++) {
      String id=state.getJSONArray("local").getJSONObject(i).getString("id");
      if(!store.query("SELECT id FROM assets WHERE id=?",id).isEmpty()) eraseLocal(id);
    }
    for(int i=0;i<state.getJSONArray("tasks").length();i++) store.getWritableDatabase().execSQL("DELETE FROM tasks WHERE id=?",new Object[]{state.getJSONArray("tasks").getString(i)});
    for(String suffix:List.of("-A","-B","-C","-NAS-only")) store.getWritableDatabase().execSQL("DELETE FROM groups_table WHERE name=?",new Object[]{state.getString("prefix")+suffix});
    state.put("local_cleaned",true);save();check(true,"phone synthetic media/tasks cleaned; NAS synthetic assets moved to recoverable trash");
  }
  @Override public void onStart() {
    context=getTargetContext();store=new Store(context);media=new Media(context,store);
    journal=new File(context.getExternalFilesDir(null),"phone-nas-acceptance.json");
    Bundle result=new Bundle();
    try {
      String origin=context.getSharedPreferences("settings",0).getString("origin","");
      if(!origin.equals("https://192.168.1.4:18443")) throw new IOException("Expected approved LAN origin; log in through app first");
      api=new Api(context,origin);
      if(journal.exists()) try(InputStream in=new FileInputStream(journal)){state=new JSONObject(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));}
      switch(args.getString("phase","")) {
        case "upload-pause" -> startUpload();
        case "upload-resume" -> resumeUpload();
        case "download-pause" -> pauseDownload();
        case "download-resume" -> resumeDownload();
        case "cleanup" -> cleanup();
        default -> throw new IOException("Unknown scoped phase");
      }
      result.putString("stream","PASS "+checks+" NAS assertions: "+args.getString("phase")+"\n");
    } catch(Exception e) {
      // Do not dump sessions, HTTP headers, library indexes, or credentials.
      result.putString("stream","FAIL "+e.getClass().getSimpleName()+": "+TransferEngine.friendly(e)+"\n");
    } finally {store.close();}
    finish(Activity.RESULT_OK,result);
  }
}
