package dev.pimg.android;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class TransferService extends JobService {
  static final int JOB = 11201;
  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  private static final class JobRun {
    Future<?> future;
  }

  private final ConcurrentHashMap<Integer, JobRun> running = new ConcurrentHashMap<>();

  static void schedule(Context context) throws Exception {
    JobInfo job =
        new JobInfo.Builder(JOB, new ComponentName(context, TransferService.class))
            .setUserInitiated(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build();
    if (context.getSystemService(JobScheduler.class).schedule(job) != JobScheduler.RESULT_SUCCESS)
      throw new IOException("系统暂不允许启动传输，请在应用前台重试");
  }

  static void scheduleLocal(Context context) throws Exception {
    JobInfo job =
        new JobInfo.Builder(JOB + 1, new ComponentName(context, TransferService.class))
            .setExpedited(true)
            .build();
    if (context.getSystemService(JobScheduler.class).schedule(job) != JobScheduler.RESULT_SUCCESS)
      throw new IOException("本地任务暂未启动，请在队列重试");
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    NotificationManager manager = getSystemService(NotificationManager.class);
    manager.createNotificationChannel(
        new NotificationChannel("transfers", "素材传输", NotificationManager.IMPORTANCE_LOW));
    Notification notification =
        new Notification.Builder(this, "transfers")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Pimg 正在整理与传输")
            .setContentText("进度保存在本机，可在应用中暂停或重试")
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build();
    if (params.isUserInitiatedJob())
      setNotification(params, JOB, notification, JOB_END_NOTIFICATION_POLICY_REMOVE);
    JobRun run = new JobRun();
    running.put(params.getJobId(), run);
    run.future =
        executor.submit(
            () -> {
              try (Store store = new Store(this)) {
                new TransferEngine(this).runQueue(store, params.getJobId() == JOB + 1);
              } finally {
                jobFinished(params, false);
                running.remove(params.getJobId(), run);
              }
            });
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    JobRun run = running.remove(params.getJobId());
    if (run != null && run.future != null) run.future.cancel(true);
    return true;
  }

  @Override
  public void onDestroy() {
    executor.shutdownNow();
    super.onDestroy();
  }

  static String friendly(Exception e) {
    return TransferEngine.friendly(e);
  }
}
