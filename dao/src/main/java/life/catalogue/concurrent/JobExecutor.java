package life.catalogue.concurrent;

import life.catalogue.api.exception.TooManyRequestsException;
import life.catalogue.api.exception.UnavailableException;
import life.catalogue.api.model.JobInfo;
import life.catalogue.api.model.User;
import life.catalogue.api.vocab.JobLane;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.common.Idle;
import life.catalogue.common.Managed;
import life.catalogue.dao.JobDao;
import life.catalogue.dao.UserCrudDao;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.Gauge;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.Timer;
import com.google.common.annotations.VisibleForTesting;

/**
 * The background job executor with several priority ordered queues, one per JobLane.
 * Each lane has its own worker pool so e.g. long running imports cannot starve regular background jobs.
 * Within a lane jobs of equal priority are executed in submission order.
 *
 * Jobs returning a serial key via getSerialBy() are additionally serialized within their lane:
 * only one job per serial key runs at any time, in submission order. This is used by sector syncs
 * which may run in parallel across projects but never within the same project.
 *
 * The executor supports notification of errors via email and blocking jobs that depend on a locked access to a single dataset.
 * A DatasetBlockingJob that finds its dataset locked fails fast and is parked here, without a worker, until the dataset
 * is unlocked - the executor listens to DatasetLock for that.
 * If a JobDao is given, every job is persisted to the job table with all its status changes.
 */
public class JobExecutor implements Managed, Idle, SomeExecutor {
  private static final Logger LOG = LoggerFactory.getLogger(JobExecutor.class);
  private static final String METRIC_GROUP_NAME = "jobs";

  private final JobConfig cfg;
  private final Map<JobLane, PriorityBlockingQueue<Runnable>> queues = new EnumMap<>(JobLane.class);
  private final ConcurrentMap<UUID, ComparableFutureTask> futures = new ConcurrentHashMap<>();
  private final SerialGate gate = new SerialGate();
  // blocked jobs waiting for a dataset lock, by dataset key. Not in any lane queue, they hold no worker
  private final Map<Integer, List<ComparableFutureTask>> lockParked = new HashMap<>();
  // set by stop() under the lockParked monitor when it drains the parking, so a job a worker only parks afterwards -
  // it is BLOCKED from inside run(), but parked in afterExecute - is ended instead of being left there forever
  private boolean parkingClosed;
  private final IntConsumer unlockListener = this::unparkLocked;
  private final UserCrudDao udao;
  private final @Nullable EmailNotification emailer;
  private final @Nullable JobDao jobDao; // optional - without it jobs are not persisted, e.g. in CLI tools
  private Map<JobLane, ColExecutor> execs;
  // pause gate: workers block before starting a job while paused, so running jobs finish and the queue survives
  private final ReentrantLock pauseLock = new ReentrantLock();
  private final Condition unpaused = pauseLock.newCondition();
  private volatile boolean paused;
  // handlers given the jobs cancelled at startup, so an owner can resubmit the ones it cares about
  private final List<Consumer<List<JobInfo>>> staleHandlers = new CopyOnWriteArrayList<>();
  private final Timer timer;

  @Override
  public void start() throws Exception {
    if (execs == null) {
      List<JobInfo> stale = List.of();
      if (jobDao != null) {
        // jobs that were waiting or running when the last server stopped can never finish
        stale = jobDao.cancelStale();
      }
      execs = new EnumMap<>(JobLane.class);
      for (JobLane lane : JobLane.values()) {
        var exec = new ColExecutor(lane, cfg.threads(lane), queues.get(lane));
        exec.allowCoreThreadTimeOut(true);
        execs.put(lane, exec);
      }
      synchronized (lockParked) {
        parkingClosed = false;
      }
      DatasetLock.addListener(unlockListener);
      // last, as the handlers resubmit and therefore need the pools
      for (var handler : staleHandlers) {
        try {
          handler.accept(stale);
        } catch (RuntimeException e) {
          LOG.error("Failed to handle the {} stale jobs of the last server run", stale.size(), e);
        }
      }
    }
  }

  /**
   * Registers a handler for the jobs that were cancelled on startup because they could never have survived
   * the last server run, so their owner can resubmit the ones it is responsible for. Called from start()
   * once the pools exist, since a handler is expected to submit.
   */
  public void onStaleJobs(Consumer<List<JobInfo>> handler) {
    staleHandlers.add(handler);
  }

  @Override
  public void stop() throws Exception {
    if (execs != null) {
      // take the queued jobs out before the pools go down so we can give them a final state.
      // shutdownNow() would drain them into a list that is thrown away, leaving their rows running forever.
      // Emptying the gate first also means a job finishing during the shutdown promotes nothing.
      var discarded = drainQueued();
      // A worker may already hold a task it has not run: parked on the pause gate, or just taken from its queue.
      // Cancel those too while the gate is still shut. A cancelled FutureTask runs nothing, so opening the gate
      // below lets the worker go without starting a job that shutdownNow would interrupt straight away.
      Set<ComparableFutureTask> drained = Collections.newSetFromMap(new IdentityHashMap<>());
      drained.addAll(discarded);
      for (var f : futures.values()) {
        if (!drained.contains(f) && f.task.getStatus() == JobStatus.WAITING) {
          discarded.add(f);
        }
      }
      // a task that already began running cannot be cancelled here, it ends via run() like any running job
      discarded.removeIf(f -> !f.cancel(false));
      // release anything blocked on the pause gate, or shutdownNow cannot get those workers back
      resume();
      for (var exec : execs.values()) {
        ExecutorUtils.shutdownNow(exec, ExecutorUtils.MILLIS_TO_DIE, TimeUnit.MILLISECONDS);
      }
      execs = null;
      DatasetLock.removeListener(unlockListener);
      // a queued job never reached run(), so nothing else will ever record an end for it
      int kept = 0;
      for (var ftask : discarded) {
        if (endBeforeStart(ftask)) kept++;
      }
      // running jobs ended themselves via afterExecute; anything left is from a job that never started
      futures.clear();
      LOG.info("Job executor stopped, discarding {} queued jobs of which {} stay waiting to be resubmitted by the next start",
        discarded.size(), kept);
    }
  }

  /**
   * Empties every lane queue, the serial gate and the parking for dataset locks.
   * @return the tasks that were waiting and will now never run
   */
  private List<ComparableFutureTask> drainQueued() {
    List<ComparableFutureTask> drained = new ArrayList<>();
    for (var q : queues.values()) {
      List<Runnable> tasks = new ArrayList<>();
      q.drainTo(tasks);
      tasks.forEach(t -> drained.add((ComparableFutureTask) t));
    }
    // a gate active task sits in a lane queue and is drained above; only the parked ones live in the gate alone
    drained.addAll(gate.clear());
    synchronized (lockParked) {
      lockParked.values().forEach(drained::addAll);
      lockParked.clear();
      parkingClosed = true;
    }
    return drained;
  }

  /**
   * Ends a job that was still queued when the executor stopped. A job that wants to be resubmitted keeps its
   * WAITING (or BLOCKED) row, which the next start() hands to the stale job handlers; any other is cancelled.
   * @return true if the job was left waiting
   */
  private boolean endBeforeStart(ComparableFutureTask ftask) {
    BackgroundJob job = ftask.task;
    if (!job.resubmitAfterStop()) {
      cancelBeforeStart(ftask);
      return false;
    }
    try {
      job.onStopBeforeStart();
    } catch (RuntimeException e) {
      LOG.error("Failed to clean up queued job {}", job.getKey(), e);
    }
    return true;
  }

  /**
   * Gives a job that never made it out of the queue its final state, as run() never got to do it.
   */
  private void cancelBeforeStart(ComparableFutureTask ftask) {
    BackgroundJob job = ftask.task;
    try {
      ftask.cancel(false);
      job.setStatus(JobStatus.CANCELED);
      job.onCancelBeforeStart();
      job.persist();
    } catch (RuntimeException e) {
      LOG.error("Failed to cancel queued job {}", job.getKey(), e);
    }
  }

  @Override
  public boolean hasStarted() {
    return execs != null;
  }

  /**
   * Stops the executor from starting any further job while the running ones are left to finish.
   *
   * This is the maintenance verb, as distinct from stop(): the queue survives, submissions are still
   * accepted so no user request is lost, and resume() picks up exactly where the pause left off.
   * stop() is the blue-green verb - it rejects submissions, interrupts what runs and discards the queue.
   */
  public void pause() {
    pauseLock.lock();
    try {
      if (!paused) {
        paused = true;
        LOG.warn("Job executor paused with {} jobs queued", queueSize());
      }
    } finally {
      pauseLock.unlock();
    }
  }

  public void resume() {
    pauseLock.lock();
    try {
      if (paused) {
        paused = false;
        unpaused.signalAll();
        LOG.warn("Job executor resumed with {} jobs queued", queueSize());
      }
    } finally {
      pauseLock.unlock();
    }
  }

  public boolean isPaused() {
    return paused;
  }

  /**
   * @return true if no job is currently executing.
   *
   * Unlike isIdle() this ignores queued work, which is exactly what a maintenance window needs to know: a
   * paused executor deliberately keeps its queue but must be running nothing before the names index is
   * swapped underneath it. It asks the jobs rather than the pools because a worker parked on the pause gate
   * still counts towards ThreadPoolExecutor.getActiveCount() while its job has not begun.
   */
  public boolean isQuiesced() {
    return !hasStarted() || futures.values().stream().noneMatch(f -> f.task.isRunning());
  }

  /**
   * Waits for the running jobs to finish.
   * @return true if the executor quiesced within the timeout
   */
  public boolean awaitQuiesced(int timeout, TimeUnit unit) throws InterruptedException {
    final long deadline = System.nanoTime() + unit.toNanos(timeout);
    while (!isQuiesced()) {
      if (System.nanoTime() > deadline) {
        return false;
      }
      TimeUnit.MILLISECONDS.sleep(100);
    }
    return true;
  }

  /**
   * @return the configuration this executor runs with, the single source of truth for all lane sizing.
   */
  public JobConfig getConfig() {
    return cfg;
  }

  static class ComparableFutureTask extends FutureTask<Void> implements Runnable, Comparable<ComparableFutureTask> {
    private static final AtomicLong SEQ = new AtomicLong();

    private final BackgroundJob task;
    // monotonic submission sequence as a FIFO tie breaker for jobs of equal priority
    private final long seq;

    public BackgroundJob getTask() {
      return task;
    }

    ComparableFutureTask(BackgroundJob runnable) {
      this(runnable, SEQ.incrementAndGet());
    }

    private ComparableFutureTask(BackgroundJob runnable, long seq) {
      super(runnable, null);
      this.task = runnable;
      this.seq = seq;
    }

    /**
     * A future runs only once, so a job that has to run again gets a new one. It keeps its place among jobs of equal priority.
     */
    ComparableFutureTask rerun() {
      return new ComparableFutureTask(task, seq);
    }

    @Override
    public int compareTo(ComparableFutureTask o) {
      int prio = this.task.getPriority().compareTo(o.task.getPriority());
      return prio != 0 ? prio : Long.compare(this.seq, o.seq);
    }
  }

  /**
   * Serializes jobs sharing the same serial key.
   * Only one job per key is ever handed to the worker pools, all others are parked here in submission order
   * and released one by one as the active job of their key finishes.
   */
  private static class SerialGate {
    private static class Group {
      ComparableFutureTask active;
      final Deque<ComparableFutureTask> parked = new ArrayDeque<>();
    }

    private final Map<Object, Group> groups = new HashMap<>();

    /**
     * @return true if the task may be executed right away, false if it was parked behind the keys active job
     */
    synchronized boolean tryAcquire(Object key, ComparableFutureTask task) {
      Group g = groups.get(key);
      if (g == null) {
        g = new Group();
        g.active = task;
        groups.put(key, g);
        return true;
      }
      g.parked.add(task);
      return false;
    }

    /**
     * Releases the key if the given task is its active job.
     * @return the next parked task to execute, which becomes the keys new active job. Null if nothing is parked.
     */
    synchronized ComparableFutureTask release(Object key, ComparableFutureTask task) {
      Group g = groups.get(key);
      if (g == null || g.active != task) {
        return null; // released before, e.g. via cancel
      }
      var next = g.parked.poll();
      if (next == null) {
        groups.remove(key);
      } else {
        g.active = next;
      }
      return next;
    }

    /**
     * Removes a parked task, e.g. when it gets cancelled.
     * @return true if the task was parked and has been removed
     */
    synchronized boolean removeParked(ComparableFutureTask task) {
      Group g = groups.get(task.getTask().getSerialBy());
      return g != null && g.parked.remove(task);
    }

    synchronized List<ComparableFutureTask> parked() {
      return groups.values().stream()
        .flatMap(g -> g.parked.stream())
        .collect(Collectors.toList());
    }

    synchronized boolean isEmpty() {
      return groups.isEmpty();
    }

    /**
     * Drops every group and returns the parked tasks. Active tasks are not returned - they are either
     * running or still sitting in a lane queue, where the caller drains them from.
     */
    synchronized List<ComparableFutureTask> clear() {
      var parked = parked();
      groups.clear();
      return parked;
    }
  }

  public JobExecutor(JobConfig cfg, MetricRegistry registry, @Nullable EmailNotification emailer, UserCrudDao udao, @Nullable JobDao jobDao) throws Exception {
    LOG.info("Created new job executor with lanes default={}/{}, import={}/{}, sync={}/{} (threads/queue)",
      cfg.threads, cfg.queue, cfg.importThreads, cfg.importQueue, cfg.syncThreads, cfg.syncQueue);
    this.cfg = cfg;
    this.udao = udao;
    this.jobDao = jobDao;
    for (JobLane lane : JobLane.values()) {
      queues.put(lane, new PriorityBlockingQueue<>(cfg.queueSize(lane)));
    }
    if (emailer == null) {
      LOG.warn("No emailer configured!");
    }
    if (jobDao == null) {
      LOG.warn("No job dao configured, jobs will not be persisted!");
    }
    this.emailer = emailer;
    // track metrics e.g. queue sizes
    for (JobLane lane : JobLane.values()) {
      final var q = queues.get(lane);
      registry.register(MetricRegistry.name(JobExecutor.class, METRIC_GROUP_NAME, "queue", lane.name().toLowerCase()), (Gauge<Integer>) q::size);
    }
    timer = registry.register(MetricRegistry.name(JobExecutor.class, METRIC_GROUP_NAME, "duration"), new Timer());
  }

  class ColExecutor extends ThreadPoolExecutor {

    public ColExecutor(JobLane lane, int threads, PriorityBlockingQueue<Runnable> queue) {
      super(threads, threads, 60L, TimeUnit.SECONDS, queue,
        new NamedThreadFactory("background-worker-" + lane.name().toLowerCase()),
        new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * The pause gate. A worker that has taken a task waits here until the executor is resumed, so a paused
     * executor starts nothing new while the jobs already running are left to finish.
     *
     * Up to one task per lane is dequeued and parked here for the duration of a pause. It has not begun -
     * BackgroundJob.run() is never entered, no status is written and no database work happens - which is why
     * isQuiesced() asks the jobs whether they are running rather than asking the pool for its active count.
     */
    @Override
    protected void beforeExecute(Thread t, Runnable r) {
      pauseLock.lock();
      try {
        while (paused) {
          unpaused.await();
        }
      } catch (InterruptedException e) {
        t.interrupt();
      } finally {
        pauseLock.unlock();
      }
      super.beforeExecute(t, r);
    }

    @Override
    protected void afterExecute(Runnable r, Throwable t) {
      // no check as we cannot submit any other jobs
      ComparableFutureTask ftask = (ComparableFutureTask) r;
      BackgroundJob job = ftask.task;
      if (t != null) {
        // what shall we do with this? Do throwables ever reach here?
        // or are they the same as wrapped with ExecutionException below???
        LOG.error("Job {} failed with {}", job.getKey(), t.getMessage(), t);
      }

      releaseSerialAndPromote(job, ftask);

      try {
        var f = futures.remove(job.getKey());
        if (f != null) {
          f.get(); //TODO: what for???
        } else {
          LOG.warn("Job {} has no future to remove", job.getKey());
        }
      } catch (InterruptedException e) {
        // ignore
      } catch (CancellationException e) {
        // the task was cancelled while queued but slipped past purge - nothing to do
      } catch (ExecutionException e) {
        // a job blocked by a dataset lock waits for it to be released, without holding a worker
        if (e.getCause() instanceof DatasetBlockedException be && job instanceof DatasetBlockingJob bj) {
          parkBlocked(bj, ftask, be);
        }
      }
      if (job.getStatus().isDone()) {
        // whatever locks a job took for its own purposes, e.g. on the sources an extended release merges, end with it
        var released = DatasetLock.unlockAll(job.getKey());
        if (!released.isEmpty()) {
          LOG.warn("Job {} ended still holding locks on datasets {}", job.getKey(), released);
        }
      }
      // mail on error if configured
      if (emailer != null && job.getStatus() == JobStatus.FAILED) {
        try {
          emailer.sendErrorMail(job);
        } catch (Exception e) {
          LOG.error("Failed to send error email for job {}", job.getKey(), e);
        }
      }
    }
  }

  /**
   * Parks a job that could not get the lock on its dataset until the dataset is unlocked.
   * The lock might have been released in the meantime, while the unlock listener found nothing to unpark yet,
   * so availability is checked again under the same monitor the listener uses.
   * A job blocked while stop() drained the parking comes too late to be drained, so it is ended right here instead.
   */
  private void parkBlocked(DatasetBlockingJob job, ComparableFutureTask ftask, DatasetBlockedException be) {
    var next = ftask.rerun();
    boolean stopped;
    synchronized (lockParked) {
      stopped = parkingClosed;
      if (!stopped) {
        futures.put(job.getKey(), next);
        if (!DatasetLock.isAvailable(be.datasetKey, job.getKey(), job.lockMode())) {
          LOG.info("Park {} job {} until dataset {} is unlocked by job {}", job.getJobName(), job.getKey(), be.datasetKey, be.blockedBy);
          lockParked.computeIfAbsent(be.datasetKey, k -> new ArrayList<>()).add(next);
          return;
        }
      }
    }
    if (stopped) {
      LOG.info("Executor stopped before {} job {} blocked by dataset {} could be parked", job.getJobName(), job.getKey(), be.datasetKey);
      endBeforeStart(next);
      return;
    }
    LOG.info("Rerun {} job {} as dataset {} got unlocked meanwhile", job.getJobName(), job.getKey(), be.datasetKey);
    requeue(next);
  }

  /**
   * Called by DatasetLock whenever a dataset got unlocked. Requeues all jobs parked for it.
   * Those that still conflict are parked again when they fail to get their lock.
   */
  private void unparkLocked(int datasetKey) {
    List<ComparableFutureTask> tasks;
    synchronized (lockParked) {
      tasks = lockParked.remove(datasetKey);
    }
    if (tasks != null) {
      for (var t : tasks) {
        LOG.info("Unpark job {} as dataset {} got unlocked", t.task.getKey(), datasetKey);
        requeue(t);
      }
    }
  }

  /**
   * A job reports BLOCKED from inside run() but is only parked once its worker reaches afterExecute.
   * Tests that act on a parked job have to await this, not the status.
   */
  @VisibleForTesting
  boolean isLockParked(UUID key) {
    synchronized (lockParked) {
      return lockParked.values().stream().flatMap(List::stream).anyMatch(t -> t.task.getKey().equals(key));
    }
  }

  private boolean removeLockParked(ComparableFutureTask ftask) {
    synchronized (lockParked) {
      for (var tasks : lockParked.values()) {
        if (tasks.remove(ftask)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Hands a task that was parked back to the pools, passing the serial gate again. Gives it a final state
   * if that fails because the executor was stopped meanwhile.
   */
  private void requeue(ComparableFutureTask ftask) {
    try {
      enqueue(ftask);
    } catch (RuntimeException e) {
      LOG.warn("Failed to requeue job {}, cancelling it", ftask.task.getKey(), e);
      futures.remove(ftask.task.getKey());
      cancelBeforeStart(ftask);
    }
  }

  /**
   * Hands a task to its pool, unless it has to wait behind the running job of its serial key.
   */
  private void enqueue(ComparableFutureTask ftask) {
    Object serial = ftask.task.getSerialBy();
    if (serial != null && !gate.tryAcquire(serial, ftask)) {
      LOG.info("Park {} job {} behind the running job serialized by {}", ftask.task.getJobName(), ftask.task.getKey(), serial);
    } else {
      dispatch(ftask);
    }
  }

  /**
   * Releases the serial key of an ended job and executes the next job parked behind it, if any.
   */
  private void releaseSerialAndPromote(BackgroundJob job, ComparableFutureTask ftask) {
    Object serial = job.getSerialBy();
    if (serial != null) {
      var next = gate.release(serial, ftask);
      if (next != null) {
        LOG.info("Unpark job {} serialized by {}", next.task.getKey(), serial);
        try {
          dispatch(next);
        } catch (RuntimeException e) {
          // the executor was stopped between the release and the dispatch, so this job never runs
          LOG.warn("Failed to unpark job {}, cancelling it", next.task.getKey(), e);
          cancelBeforeStart(next);
        }
      }
    }
  }

  /**
   * The single place a task is handed to a worker pool. Every path that starts a job goes through here -
   * the submit tail, the serial gate promotion and the rerun of a job blocked by a dataset lock - so a gate on running
   * work only has to be applied once.
   */
  private void dispatch(ComparableFutureTask ftask) {
    var pools = execs;
    if (pools == null) {
      throw new UnavailableException("The job executor is not running");
    }
    pools.get(ftask.task.getLane()).execute(ftask);
  }

  public int queueSize() {
    return (int) queuedStream().count();
  }

  public int queueSize(JobLane lane) {
    return (int) queuedStream().filter(j -> j.getLane() == lane).count();
  }

  /**
   * @return true if all queues are empty
   */
  public boolean hasEmptyQueue() {
    return queuedStream().findAny().isEmpty();
  }

  /**
   * Every job the executor still owns that has not started yet, wherever it currently sits: a lane queue,
   * the serial gate, the parking for a dataset lock, or a worker parked on the pause gate. Reading this off the jobs rather than off the
   * queues is what keeps a paused executor honest - a task a worker has already taken is out of its
   * PriorityBlockingQueue but has not begun, and used to be invisible to the whole queue API.
   */
  private Stream<BackgroundJob> queuedStream() {
    return futures.values().stream()
                  .map(f -> f.task)
                  .filter(j -> j.getStatus().isQueued());
  }

  /**
   * @return true if the executor has no actively running threads and all queues are empty
   */
  @Override
  public boolean isIdle() {
    return !hasStarted() || hasEmptyQueue() && execs.values().stream().allMatch(ex -> ex.getActiveCount() == 0);
  }

  public BackgroundJob cancel (UUID key, int user) {
    ComparableFutureTask f = futures.remove(key);
    if (f != null) {
      BackgroundJob job = f.task;
      LOG.info("Canceled job {} by user {}", job.getKey(), user);
      // a job that is actually executing is interrupted and finishes via run(),
      // marking itself CANCELED. A job that never produced output - still queued
      // (WAITING) or blocked on a dataset lock (BLOCKED) - won't reach run() cleanly,
      // so mark and clean it up explicitly here.
      final JobStatus st = job.getStatus();
      f.cancel(true);
      if (st == JobStatus.WAITING || st == JobStatus.BLOCKED) {
        // a job parked for a dataset lock sits in no lane queue and released its serial key when it got blocked
        if (!removeLockParked(f) && (job.getSerialBy() == null || !gate.removeParked(f))) {
          // the job sat in an executor queue: remove it and release its serial key if it held one
          execs.get(job.getLane()).purge();
          releaseSerialAndPromote(job, f);
        }
        job.setStatus(JobStatus.CANCELED);
        job.onCancelBeforeStart();
        job.persist();
      }
      return job;
    }
    return null;
  }

  public BackgroundJob getJob(UUID key) {
    if (key!=null) {
      ComparableFutureTask f = futures.get(key);
      if (f != null) {
        return f.task;
      }
    }
    return null;
  }

  /**
   * Checks if a job with the given key is currently queued or running.
   * @param key
   * @return
   */
  public boolean exists(UUID key) {
    return futures.containsKey(key);
  }

  public <T extends BackgroundJob> List<T> getQueueByJobClass(Class<T> jobClass) {
    return getQueueStream()
      .filter(jobClass::isInstance)
      .map(job -> (T) job)
      .collect(Collectors.toList());
  }

  public List<DatasetBlockingJob> getQueueByDataset(int datasetKey) {
    return getQueueStream()
      .filter(DatasetBlockingJob.class::isInstance)
      .map(DatasetBlockingJob.class::cast)
      .filter(job -> job.datasetKey==datasetKey)
      .collect(Collectors.toList());
  }

  public List<BackgroundJob> getQueue() {
    return getQueueStream().collect(Collectors.toList());
  }

  /**
   * The running and queued jobs in the order they are executed: by priority, then in submission order. That is the
   * order the jobs of one lane and serial key run in. The futures map is keyed by random job keys, so the order of
   * its values says nothing, and the syncs of a project queued in their sync order were listed in any order.
   */
  private Stream<BackgroundJob> getQueueStream() {
    return futures.values().stream()
                  .sorted()
                  .map(f -> f.task)
                  .filter(j -> j.isRunning() || j.getStatus().isQueued());
  }

  @Override
  public void submit(BackgroundJob job) {
    if (job == null) {
      throw new NullPointerException();
    }
    assertOnline();
    final JobLane lane = job.getLane();
    if (queueSize(lane) >= cfg.queueSize(lane)) {
      throw new TooManyRequestsException("The " + lane + " job queue is full, please try again later");
    }
    // look for duplicates in the queue and count the users jobs of the same class group
    final var group = job.maxPerUserClass();
    int jobCnt = 0;
    for (BackgroundJob qj : getQueue()) {
      if (job.isDuplicate(qj)) {
        throw new IllegalArgumentException("An identical job " + qj.getKey() + " is queued already");
      }
      if (qj.getUserKey() == job.getUserKey() && qj.maxPerUserClass() == group) {
        jobCnt++;
      }
    }
    // make sure all components needed for the job have started before we even submit the job
    job.assertComponentsOnline();
    // check user
    User user = udao.get(job.getUserKey());
    if (user == null) {
      throw new IllegalArgumentException("No user "+job.getUserKey()+" existing");
    }
    // are number of jobs per user restricted?
    if (!user.isAdmin() && jobCnt >= jobUserLimit(job)) {
      throw new TooManyRequestsException(user.getUsername() + " already runs the maximum allowed number of " + group.getSimpleName() + " jobs");
    }

    LOG.info("Scheduling new {} job {} by user {}: {}<{}>", job.getJobName(), job.getKey(), job.getUserKey(), user.getName(), user.getEmail());
    job.setUser(user);
    job.setEmailer(emailer);
    job.setTimer(timer);
    job.setCfg(cfg);
    final boolean newJob = persistSubmission(job);
    var ftask = new ComparableFutureTask(job);
    futures.put(job.getKey(), ftask);
    try {
      enqueue(ftask);
    } catch (RuntimeException e) {
      futures.remove(job.getKey());
      if (newJob && jobDao != null) {
        jobDao.delete(job.getKey());
      }
      throw e;
    }
  }

  /**
   * Writes the job to the job table when it is first submitted.
   * Blocked jobs being resubmitted already have their record and only get updated.
   * @return true if a new job record was created
   */
  private boolean persistSubmission(BackgroundJob job) {
    if (jobDao != null) {
      job.setPersister(jobDao::update);
      if (job.getStatus() == JobStatus.WAITING) {
        jobDao.create(job);
        return true;
      } else {
        job.persist();
      }
    }
    return false;
  }

  /**
   * The limits are configured by the simple name of the class jobs are grouped by, e.g. DatasetExportJob for all exports.
   */
  private int jobUserLimit(BackgroundJob job) {
    return cfg.userLimit.getOrDefault(job.maxPerUserClass().getSimpleName(), Integer.MAX_VALUE);
  }

}
