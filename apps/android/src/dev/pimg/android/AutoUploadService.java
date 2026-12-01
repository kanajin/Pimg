package dev.pimg.android;

import android.app.job.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Ordinary constrained jobs only. No foreground-service or UIDT exemptions. */
public final class AutoUploadService extends JobService {
  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final ConcurrentHashMap<Integer, Run> runs = new ConcurrentHashMap<>();

  private static final class Run {
    Future<?> future;
    final AtomicBoolean stopped = new AtomicBoolean();
  }

  @Override
  public boolean onStartJob(JobParameters params) {
    Run run = new Run();
    runs.put(params.getJobId(), run);
    run.future =
        executor.submit(
            () -> {
              try (Store store = new Store(this)) {
                new AutoUpload(this, store)
                    .run(params.getExtras().getString("token", ""), params.getNetwork());
              } finally {
                runs.remove(params.getJobId(), run);
                if (!run.stopped.get()) jobFinished(params, false);
              }
            });
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    getSharedPreferences("auto-runtime", 0)
        .edit()
        .putLong("last_stop", System.currentTimeMillis())
        .putInt("stop_reason", params.getStopReason())
        .apply();
    Run run = runs.remove(params.getJobId());
    if (run != null) {
      run.stopped.set(true);
      if (run.future != null) run.future.cancel(true);
    }
    return true;
  }

  @Override
  public void onDestroy() {
    executor.shutdownNow();
    super.onDestroy();
  }
}
