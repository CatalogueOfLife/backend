package life.catalogue.concurrent;

import life.catalogue.api.exception.TooManyRequestsException;
import life.catalogue.api.exception.UnavailableException;
import life.catalogue.api.model.User;
import life.catalogue.api.vocab.JobPriority;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.dao.JobDao;
import life.catalogue.dao.UserCrudDao;

import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.codahale.metrics.MetricRegistry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

public class JobExecutorTest {
  JobExecutor exec;
  ConcurrentLinkedQueue<UUID> finished;
  Map<UUID, JobStatus> status;
  final static User user = new User();

  static class Runme extends BackgroundJob {
    final int num;

    Runme(int num, JobPriority priority) {
      super(priority, JobExecutorTest.user.getKey());
      this.num = num;
    }

    @Override
    public void execute() throws Exception {
      System.out.println(num);
    }
  }

  @Before
  public void init() throws Exception {
    user.setKey(1);
    user.setUsername("foo");
    user.setLastname("Bar");
    UserCrudDao dao = mock(UserCrudDao.class);
    doReturn(user).when(dao).get(any());

    exec = new JobExecutor(JobConfig.withThreads(2), new MetricRegistry(), null, dao, null);
    exec.start();
    finished = new ConcurrentLinkedQueue<>();
    status = new ConcurrentHashMap<>();
  }

  @After
  public void down() throws Exception {
    exec.stop();
    System.out.println("\nJobs run:");
    finished.forEach(System.out::println);
    System.out.println("\n");
    status.forEach((k,v) -> {
      System.out.println(String.format("%s -> %s", k, v));
    });
  }

  @Test
  public void ordering() {
    List<JobExecutor.ComparableFutureTask> tasks = new ArrayList<>();
    tasks.add(new JobExecutor.ComparableFutureTask(new Runme(1, JobPriority.HIGH)));
    tasks.add(new JobExecutor.ComparableFutureTask(new Runme(2, JobPriority.LOW)));
    tasks.add(new JobExecutor.ComparableFutureTask(new Runme(3, JobPriority.HIGH)));
    tasks.add(new JobExecutor.ComparableFutureTask(new Runme(4, JobPriority.LOW)));
    tasks.add(new JobExecutor.ComparableFutureTask(new Runme(5, JobPriority.HIGH)));

    int h1 = tasks.get(0).hashCode();
    int h2 = tasks.get(1).hashCode();
    int h3 = tasks.get(2).hashCode();
    int h4 = tasks.get(3).hashCode();
    int h5 = tasks.get(4).hashCode();

    Collections.sort(tasks);

    assertEquals(h1, tasks.get(0).hashCode());
    assertEquals(h3, tasks.get(1).hashCode());
    assertEquals(h5, tasks.get(2).hashCode());
    assertEquals(h2, tasks.get(3).hashCode());
    assertEquals(h4, tasks.get(4).hashCode());
  }


  @Test
  public void exceptions() throws Exception {
    exec.submit(new FailJob());
    exec.submit(new FailJob());
  }

  /** Reports a stage like a real job does, so we can see what is left of it once it ends. */
  static class SteppingJob extends BackgroundJob {
    final boolean fail;
    String terminalStep;

    SteppingJob(boolean fail) {
      super(1);
      this.fail = fail;
    }

    @Override
    public void execute() throws Exception {
      setStep("downloading");
      if (fail) {
        throw new IllegalStateException("boom while downloading");
      }
    }

    @Override
    protected void onFinish() {
      if (terminalStep != null) {
        setStep(terminalStep);
      }
    }
  }

  /**
   * A step describes a running job, so a successful one must not keep the stage it happened to stop at -
   * that is how a finished import ended up reading "Finished - Downloading".
   */
  @Test
  public void stepClearedOnSuccess() throws Exception {
    var job = new SteppingJob(false);
    job.run();
    assertEquals(JobStatus.FINISHED, job.getStatus());
    assertNull(job.getStep());
  }

  /** onFinish runs after the clear, so a job can still report how it ended. */
  @Test
  public void terminalStepSurvives() throws Exception {
    var job = new SteppingJob(false);
    job.terminalStep = "unchanged";
    job.run();
    assertEquals(JobStatus.FINISHED, job.getStatus());
    assertEquals("unchanged", job.getStep());
  }

  /** Where a job stopped is the interesting part when it did not succeed, so that step is kept. */
  @Test
  public void stepKeptOnFailure() throws Exception {
    var job = new SteppingJob(true);
    job.run();
    assertEquals(JobStatus.FAILED, job.getStatus());
    assertEquals("downloading", job.getStep());
  }

  /** Dies from an Error rather than an Exception, like a job that exhausts the heap. */
  static class ErrorJob extends BackgroundJob {

    ErrorJob() {
      super(1);
    }

    @Override
    public void execute() throws Exception {
      setStep("inserting");
      throw new OutOfMemoryError("Java heap space");
    }
  }

  /**
   * An Error is no Exception, so a job killed by one used to leave its record as it was - still running,
   * no error, no finish time - which is how the ITIS import of 2026-08-31 lost its heap exhaustion.
   * Record it like any other failure, but let it keep flying: a broken JVM is not ours to swallow.
   */
  @Test
  public void errorRecordedAndRethrown() {
    var job = new ErrorJob();
    var err = assertThrows(OutOfMemoryError.class, job::run);
    assertEquals("Java heap space", err.getMessage());
    assertEquals(JobStatus.FAILED, job.getStatus());
    assertSame(err, job.getError());
    assertEquals("inserting", job.getStep());
    assertNotNull(job.getFinished());
  }

  /** Throws a cancellation the way a library reports it, wrapped into an unchecked exception. */
  static class WrappedInterruptJob extends BackgroundJob {
    private final Exception ex;

    WrappedInterruptJob(Exception ex) {
      super(1);
      this.ex = ex;
    }

    @Override
    public void execute() throws Exception {
      setStep("processing");
      throw ex;
    }
  }

  /**
   * The elasticsearch client catches the interrupt of a cancelled job waiting for a response and rethrows it as a plain
   * RuntimeException, which recorded a cancelled search export as failed with "thread waiting for the response was interrupted".
   */
  @Test
  public void wrappedInterruptIsCancel() {
    var esStyle = new RuntimeException("thread waiting for the response was interrupted", new InterruptedException());
    var unchecked = new InterruptedRuntimeException("cancelled");
    for (Exception ex : List.of(esStyle, unchecked, new IllegalStateException("outer", esStyle))) {
      var job = new WrappedInterruptJob(ex);
      job.run();
      assertEquals(JobStatus.CANCELED, job.getStatus());
      assertNull(job.getError());
      assertEquals("processing", job.getStep());
    }
    // a timeout is no cancellation
    var job = new WrappedInterruptJob(new RuntimeException(new SocketTimeoutException("Read timed out")));
    job.run();
    assertEquals(JobStatus.FAILED, job.getStatus());
  }

  static class FailJob extends BackgroundJob {

    public FailJob() {
      super(1);
    }

    @Override
    public void execute() throws Exception {
      System.out.println("Run for fail " + getKey());
      throw new IllegalStateException(getClass().getSimpleName());
    }
  }

  class BlockJob extends DatasetBlockingJob {

    public BlockJob() {
      this(1);
    }

    public BlockJob(int datasetKey) {
      super(datasetKey, 1, JobPriority.MEDIUM);
      System.out.println(getClass().getSimpleName() + " " + getKey());
    }

    @Override
    protected void runWithLock() throws Exception {
      System.out.println("run " + getClass().getSimpleName() + " " + getKey());
    }

    @Override
    protected void onFinishLocked() throws Exception {
      if (getStatus().isDone()) {
        System.out.println("Done " + getClass().getSimpleName() + " " + getKey());
        finished.add(getKey());
      } else {
        System.out.println("Not done, "+getStatus()+ ": "+ getClass().getSimpleName() + " " + getKey());
      }
      status.put(getKey(), getStatus());
    }
  }

  class WaitJob extends BlockJob {
    final int ms;

    public WaitJob(int ms) {
      this.ms = ms;
    }

    @Override
    protected void runWithLock() throws Exception {
      TimeUnit.MILLISECONDS.sleep(ms);
    }
  }

  static class SleepJob extends BackgroundJob {
    final int ms;

    SleepJob(int ms) {
      super(1);
      this.ms = ms;
    }

    @Override
    public void execute() throws Exception {
      setStep("sleeping");
      TimeUnit.MILLISECONDS.sleep(ms);
    }
  }

  /**
   * Builds an executor with a mocked JobDao that records the job status at the time of every persistence call.
   */
  private JobExecutor persistingExecutor(int threads, Map<UUID, List<JobStatus>> persisted) throws Exception {
    UserCrudDao udao = mock(UserCrudDao.class);
    doReturn(user).when(udao).get(any());
    JobDao jdao = mock(JobDao.class);
    doAnswer(inv -> {
      BackgroundJob job = inv.getArgument(0);
      persisted.computeIfAbsent(job.getKey(), k -> new CopyOnWriteArrayList<>()).add(job.getStatus());
      return null;
    }).when(jdao).create(any(BackgroundJob.class));
    doAnswer(inv -> {
      BackgroundJob job = inv.getArgument(0);
      persisted.computeIfAbsent(job.getKey(), k -> new CopyOnWriteArrayList<>()).add(job.getStatus());
      return null;
    }).when(jdao).update(any(BackgroundJob.class));
    var ex = new JobExecutor(JobConfig.withThreads(threads), new MetricRegistry(), null, udao, jdao);
    ex.start();
    return ex;
  }

  private void awaitIdle(JobExecutor ex) throws InterruptedException {
    while (!ex.isIdle()) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
  }

  @Test
  public void persistLifecycle() throws Exception {
    Map<UUID, List<JobStatus>> persisted = new ConcurrentHashMap<>();
    var ex = persistingExecutor(2, persisted);

    var good = new Runme(1, JobPriority.MEDIUM);
    var bad = new FailJob();
    ex.submit(good);
    ex.submit(bad);
    awaitIdle(ex);
    ex.stop();

    assertEquals(List.of(JobStatus.WAITING, JobStatus.RUNNING, JobStatus.FINISHED), persisted.get(good.getKey()));
    assertEquals(List.of(JobStatus.WAITING, JobStatus.RUNNING, JobStatus.FAILED), persisted.get(bad.getKey()));
  }

  @Test
  public void persistStep() throws Exception {
    Map<UUID, List<JobStatus>> persisted = new ConcurrentHashMap<>();
    var ex = persistingExecutor(2, persisted);

    var job = new SleepJob(5);
    ex.submit(job);
    awaitIdle(ex);
    ex.stop();

    // the setStep call adds one more RUNNING persistence in between
    assertEquals(List.of(JobStatus.WAITING, JobStatus.RUNNING, JobStatus.RUNNING, JobStatus.FINISHED), persisted.get(job.getKey()));
    // the step was persisted while running but cleared again on success, see stepClearedOnSuccess
    assertNull(job.getStep());
  }

  @Test
  public void persistCancelBeforeStart() throws Exception {
    Map<UUID, List<JobStatus>> persisted = new ConcurrentHashMap<>();
    var ex = persistingExecutor(1, persisted);

    // occupy the single thread, then queue another job and cancel it before it ever runs
    ex.submit(new SleepJob(200));
    var queued = new SleepJob(10);
    ex.submit(queued);
    var canceled = ex.cancel(queued.getKey(), user.getKey());

    assertEquals(JobStatus.CANCELED, canceled.getStatus());
    var statuses = persisted.get(queued.getKey());
    assertEquals(JobStatus.WAITING, statuses.get(0));
    assertEquals(JobStatus.CANCELED, statuses.get(statuses.size() - 1));

    awaitIdle(ex);
    ex.stop();
    assertTrue(persisted.get(queued.getKey()).stream().noneMatch(s -> s == JobStatus.RUNNING || s == JobStatus.FINISHED));
  }

  static class LatchJob extends BackgroundJob {
    final CountDownLatch latch;

    LatchJob(CountDownLatch latch) {
      super(JobExecutorTest.user.getKey());
      this.latch = latch;
    }

    @Override
    public void execute() throws Exception {
      latch.await(10, TimeUnit.SECONDS);
    }
  }
  static class PlainJob extends LatchJob {
    PlainJob(CountDownLatch latch) {
      super(latch);
    }
  }
  static abstract class GroupedJob extends LatchJob {
    GroupedJob(CountDownLatch latch) {
      super(latch);
    }
    @Override
    public Class<? extends BackgroundJob> maxPerUserClass() {
      return GroupedJob.class;
    }
  }
  static class GroupedJobA extends GroupedJob {
    GroupedJobA(CountDownLatch latch) {
      super(latch);
    }
  }
  static class GroupedJobB extends GroupedJob {
    GroupedJobB(CountDownLatch latch) {
      super(latch);
    }
  }

  /**
   * A user limit applies to the jobs of its class group alone, and is configured by the name of that group.
   * Jobs of any other class used to count against it, and a limit for a group like DatasetExportJob never applied
   * as it was looked up by the concrete class name.
   */
  @Test
  public void userLimits() throws Exception {
    UserCrudDao udao = mock(UserCrudDao.class);
    doReturn(user).when(udao).get(any());
    var cfg = JobConfig.withThreads(1);
    cfg.userLimit.put("GroupedJob", 2);
    cfg.userLimit.put("PlainJob", 1);
    var ex = new JobExecutor(cfg, new MetricRegistry(), null, udao, null);
    ex.start();
    var latch = new CountDownLatch(1);
    try {
      // two jobs of another class do not count against the group
      ex.submit(new LatchJob(latch));
      ex.submit(new LatchJob(latch));
      ex.submit(new PlainJob(latch));
      assertThrows(TooManyRequestsException.class, () -> ex.submit(new PlainJob(latch)));

      // the group limit covers all its classes
      ex.submit(new GroupedJobA(latch));
      ex.submit(new GroupedJobB(latch));
      assertThrows(TooManyRequestsException.class, () -> ex.submit(new GroupedJobA(latch)));
      assertThrows(TooManyRequestsException.class, () -> ex.submit(new GroupedJobB(latch)));
      assertEquals(5, ex.getQueue().size());

      // admins are not limited
      user.setRoles(Set.of(User.Role.ADMIN));
      ex.submit(new GroupedJobA(latch));
    } finally {
      user.setRoles(Set.of());
      latch.countDown();
      ex.stop();
    }
  }

  static class SerialJob extends BackgroundJob {
    static final Map<Object, AtomicInteger> RUNNING = new ConcurrentHashMap<>();
    static final AtomicBoolean VIOLATION = new AtomicBoolean();

    final Object serial;
    final int num;
    final int ms;
    final List<String> done;

    SerialJob(Object serial, int num, int ms, List<String> done) {
      super(1);
      this.serial = serial;
      this.num = num;
      this.ms = ms;
      this.done = done;
    }

    @Override
    public Object getSerialBy() {
      return serial;
    }

    @Override
    public void execute() throws Exception {
      var active = RUNNING.computeIfAbsent(serial, k -> new AtomicInteger());
      if (active.incrementAndGet() > 1) {
        VIOLATION.set(true);
      }
      try {
        TimeUnit.MILLISECONDS.sleep(ms);
        done.add(serial + "-" + num);
      } finally {
        active.decrementAndGet();
      }
    }
  }

  @Test
  public void serializedJobs() throws Exception {
    SerialJob.RUNNING.clear();
    SerialJob.VIOLATION.set(false);
    UserCrudDao dao = mock(UserCrudDao.class);
    doReturn(user).when(dao).get(any());
    var ex = new JobExecutor(JobConfig.withThreads(4), new MetricRegistry(), null, dao, null);
    ex.start();

    List<String> done = new CopyOnWriteArrayList<>();
    for (int num = 1; num <= 4; num++) {
      ex.submit(new SerialJob("a", num, 20, done));
      ex.submit(new SerialJob("b", num, 10, done));
    }
    while (!ex.isIdle()) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    ex.stop();

    assertFalse("two jobs with the same serial key ran concurrently", SerialJob.VIOLATION.get());
    assertEquals(8, done.size());
    // per serial key the completion order must follow the submission order
    for (String key : List.of("a", "b")) {
      var perKey = done.stream().filter(d -> d.startsWith(key)).collect(Collectors.toList());
      assertEquals(List.of(key + "-1", key + "-2", key + "-3", key + "-4"), perKey);
    }
  }

  /**
   * The queue is listed in the order the jobs run in, not in the order of their random keys:
   * the sectors of a project synced in SectorSyncOrder looked reversed in the job queue of the UI.
   */
  @Test
  public void queueInRunOrder() throws Exception {
    SerialJob.RUNNING.clear();
    SerialJob.VIOLATION.set(false);
    UserCrudDao dao = mock(UserCrudDao.class);
    doReturn(user).when(dao).get(any());
    var ex = new JobExecutor(JobConfig.withThreads(2), new MetricRegistry(), null, dao, null);
    ex.start();

    List<String> done = new CopyOnWriteArrayList<>();
    List<UUID> submitted = new ArrayList<>();
    for (int num = 1; num <= 20; num++) {
      var job = new SerialJob("a", num, num == 1 ? 500 : 1, done);
      ex.submit(job);
      submitted.add(job.getKey());
    }
    assertEquals(submitted, ex.getQueue().stream().map(BackgroundJob::getKey).collect(Collectors.toList()));

    while (!ex.isIdle()) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    ex.stop();
    assertEquals(20, done.size());
  }

  @Test
  public void cancelSerializedJobs() throws Exception {
    SerialJob.RUNNING.clear();
    SerialJob.VIOLATION.set(false);
    UserCrudDao dao = mock(UserCrudDao.class);
    doReturn(user).when(dao).get(any());
    var ex = new JobExecutor(JobConfig.withThreads(2), new MetricRegistry(), null, dao, null);
    ex.start();

    List<String> done = new CopyOnWriteArrayList<>();
    var j1 = new SerialJob("a", 1, 200, done);
    var j2 = new SerialJob("a", 2, 10, done);
    var j3 = new SerialJob("a", 3, 10, done);
    ex.submit(j1);
    ex.submit(j2);
    ex.submit(j3);

    // j2 is parked behind the running j1 - cancelling it must not block j3
    var canceled = ex.cancel(j2.getKey(), user.getKey());
    assertEquals(JobStatus.CANCELED, canceled.getStatus());

    while (!ex.isIdle()) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    ex.stop();

    assertFalse(SerialJob.VIOLATION.get());
    assertEquals(List.of("a-1", "a-3"), done);
  }

  @Test
  public void resubmitBlocked() throws Exception {
    exec.submit(new BlockJob());
    exec.submit(new WaitJob(25));
    exec.submit(new WaitJob(10));
    exec.submit(new BlockJob());
    exec.submit(new BlockJob());
    exec.submit(new BlockJob());

    // we need to wait before we can shutdown the executor - otherwise job resubmissions will not work
    while (!exec.isIdle()) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    exec.stop();
    assertEquals(6, finished.size());
  }

  /**
   * Holds an exclusive lock on dataset 7 for a job that is not known to the executor, like an extended release
   * locking a source it merges.
   */
  private UUID lockDataset7() {
    var holder = UUID.randomUUID();
    assertNull(DatasetLock.tryLock(7, holder, DatasetLock.Mode.EXCLUSIVE));
    return holder;
  }

  private void awaitStatus(BackgroundJob job, JobStatus status) throws InterruptedException {
    for (int i = 0; i < 400 && job.getStatus() != status; i++) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    assertEquals(status, job.getStatus());
  }

  /**
   * A job is BLOCKED before its worker parks it, so whatever acts on a parked job awaits the parking.
   */
  private static void awaitParked(JobExecutor ex, BackgroundJob job) throws InterruptedException {
    await("job " + job.getKey() + " is parked for its dataset lock", () -> ex.isLockParked(job.getKey()));
  }

  /**
   * A job is FINISHED before its onFinish runs, which is where a DatasetBlockingJob releases its lock and BlockJob records
   * it in finished. Anything done there has to be awaited after the status, not asserted right away.
   */
  private static void await(String message, BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 400 && !condition.getAsBoolean(); i++) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    assertTrue(message, condition.getAsBoolean());
  }

  /**
   * A job blocked by a dataset lock must not hold the only worker of its lane while it waits,
   * and runs as soon as the dataset is unlocked.
   */
  @Test
  public void blockedJobHoldsNoWorker() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    var holder = lockDataset7();
    try {
      var blocked = new BlockJob(7);
      ex.submit(blocked);
      awaitStatus(blocked, JobStatus.BLOCKED);
      awaitParked(ex, blocked);
      assertEquals(1, ex.queueSize());

      // the single worker is free for other jobs
      var other = new MarkJob(2, 1);
      ex.submit(other);
      awaitStatus(other, JobStatus.FINISHED);
      assertEquals(JobStatus.BLOCKED, blocked.getStatus());

      DatasetLock.unlock(7, holder);
      awaitStatus(blocked, JobStatus.FINISHED);
      await("the job finished", () -> finished.contains(blocked.getKey()));
      await("the job released its own lock", () -> DatasetLock.isLocked(7).isEmpty());
    } finally {
      ex.stop();
      DatasetLock.unlockAll(holder);
    }
  }

  /**
   * A job can block on another dataset than its own before it locks anything, like a release waiting for the archiving
   * of a just published one. It is parked holding no lock and runs once that other dataset is unlocked.
   */
  @Test
  public void blockedBeforeLock() throws Exception {
    var ex = singleThreaded();
    ex.start();
    var holder = lockDataset7();
    try {
      var blocked = new BlockJob(1) {
        @Override
        protected void beforeLock() {
          var holders = DatasetLock.holders(7);
          if (!holders.isEmpty()) {
            throw new DatasetBlockedException(holders.iterator().next(), 7);
          }
        }
      };
      ex.submit(blocked);
      awaitStatus(blocked, JobStatus.BLOCKED);
      awaitParked(ex, blocked);
      assertTrue("a parked job holds no lock on its own dataset", DatasetLock.isLocked(1).isEmpty());

      DatasetLock.unlock(7, holder);
      awaitStatus(blocked, JobStatus.FINISHED);
      await("the job finished", () -> finished.contains(blocked.getKey()));
      await("the job released its own lock", () -> DatasetLock.isLocked(1).isEmpty());
    } finally {
      ex.stop();
      DatasetLock.unlockAll(holder);
    }
  }

  @Test
  public void cancelLockParked() throws Exception {
    var ex = singleThreaded();
    ex.start();
    var holder = lockDataset7();
    try {
      var blocked = new BlockJob(7);
      ex.submit(blocked);
      awaitStatus(blocked, JobStatus.BLOCKED);
      awaitParked(ex, blocked);
      ex.cancel(blocked.getKey(), user.getKey());
      assertEquals(JobStatus.CANCELED, blocked.getStatus());
      assertTrue(ex.hasEmptyQueue());

      DatasetLock.unlock(7, holder);
      TimeUnit.MILLISECONDS.sleep(50);
      assertFalse("a cancelled job never runs", finished.contains(blocked.getKey()));
      assertEquals(JobStatus.CANCELED, blocked.getStatus());
    } finally {
      ex.stop();
      DatasetLock.unlockAll(holder);
    }
  }

  @Test
  public void stopCancelsLockParked() throws Exception {
    var ex = singleThreaded();
    ex.start();
    var holder = lockDataset7();
    try {
      var blocked = new BlockJob(7);
      ex.submit(blocked);
      awaitStatus(blocked, JobStatus.BLOCKED);
      awaitParked(ex, blocked);
      ex.stop();
      assertEquals(JobStatus.CANCELED, blocked.getStatus());
    } finally {
      DatasetLock.unlockAll(holder);
    }
  }

  /**
   * A job reports BLOCKED from inside run(), but its worker parks it only afterwards, once it persisted that state.
   * A stop in between found nothing to drain and the job was parked by a stopped executor, staying BLOCKED for good.
   */
  @Test
  public void stopCancelsJobBlockedBeforeParked() throws Exception {
    class SlowBlockJob extends BlockJob {
      SlowBlockJob() {
        super(7);
      }

      @Override
      protected void persist() {
        super.persist();
        if (getStatus() == JobStatus.BLOCKED) {
          // a db write on a busy server: the executor is stopped while this worker has not parked the job yet
          try {
            TimeUnit.MILLISECONDS.sleep(500);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
    }
    var ex = singleThreaded();
    ex.start();
    var holder = lockDataset7();
    try {
      var blocked = new SlowBlockJob();
      ex.submit(blocked);
      awaitStatus(blocked, JobStatus.BLOCKED);
      assertFalse(ex.isLockParked(blocked.getKey()));
      ex.stop();
      assertEquals(JobStatus.CANCELED, blocked.getStatus());
      assertFalse(ex.isLockParked(blocked.getKey()));
    } finally {
      DatasetLock.unlockAll(holder);
    }
  }

  /**
   * Jobs that share their lock run at the same time: both wait for each other, which would never end if one was
   * blocked by the other.
   */
  @Test
  public void sharedLocksRunTogether() throws Exception {
    var latch = new CountDownLatch(2);
    class SharedJob extends BlockJob {
      SharedJob() {
        super(8);
      }

      @Override
      public DatasetLock.Mode lockMode() {
        return DatasetLock.Mode.SHARED;
      }

      @Override
      protected void runWithLock() throws Exception {
        latch.countDown();
        if (!latch.await(5, TimeUnit.SECONDS)) {
          throw new IllegalStateException("the other shared job never ran");
        }
      }

      @Override
      protected void onFinishLocked() throws Exception {
        super.onFinishLocked();
        // a job is FINISHED before its onFinish releases the lock. Widen that gap, as a loaded build agent does
        TimeUnit.MILLISECONDS.sleep(200);
      }
    }
    var j1 = new SharedJob();
    var j2 = new SharedJob();
    exec.submit(j1);
    exec.submit(j2);
    awaitStatus(j1, JobStatus.FINISHED);
    awaitStatus(j2, JobStatus.FINISHED);
    await("both shared jobs released their lock", () -> DatasetLock.isLocked(8).isEmpty());
  }

  /**
   * Records that it ran, so a test can tell a discarded job from an executed one.
   * Duplicates are keyed by num rather than the job key, so a resubmit of "the same" job is detectable.
   */
  static class MarkJob extends BackgroundJob {
    static final List<Integer> RAN = new CopyOnWriteArrayList<>();
    final int num;
    final int ms;

    MarkJob(int num, int ms) {
      super(1);
      this.num = num;
      this.ms = ms;
    }

    @Override
    public void execute() throws Exception {
      RAN.add(num);
      if (ms > 0) {
        TimeUnit.MILLISECONDS.sleep(ms);
      }
    }

    @Override
    public boolean isDuplicate(BackgroundJob other) {
      return other instanceof MarkJob && ((MarkJob) other).num == num;
    }
  }

  private JobExecutor singleThreaded() throws Exception {
    UserCrudDao dao = mock(UserCrudDao.class);
    doReturn(user).when(dao).get(any());
    return new JobExecutor(JobConfig.withThreads(1), new MetricRegistry(), null, dao, null);
  }

  /** Submits a long job and waits until the single worker really picked it up, so the next submit queues. */
  private MarkJob occupyTheWorker(JobExecutor ex, int ms) throws Exception {
    var running = new MarkJob(1, ms);
    ex.submit(running);
    while (!MarkJob.RAN.contains(1)) {
      TimeUnit.MILLISECONDS.sleep(5);
    }
    return running;
  }

  @Test
  public void submitBeforeStartIs503() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    // the constructor no longer starts the pools: cancelStale() must not fire while another app still runs jobs
    assertFalse(ex.hasStarted());
    assertThrows(UnavailableException.class, () -> ex.submit(new MarkJob(1, 0)));

    ex.start();
    assertTrue(ex.hasStarted());
    ex.submit(new MarkJob(1, 0));
    awaitIdle(ex);
    ex.stop();
  }

  @Test
  public void stopDoesNotStartQueuedJobs() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    occupyTheWorker(ex, 300);

    var queued = new MarkJob(2, 0);
    ex.submit(queued);
    assertEquals(1, ex.queueSize());

    ex.stop();

    // the orderly ThreadPoolExecutor.shutdown() keeps draining its work queue, so it would have run job 2 too
    assertEquals(List.of(1), MarkJob.RAN);
    // and a job that never reached run() still gets a final state, or its row would stay waiting forever
    assertEquals(JobStatus.CANCELED, queued.getStatus());
    assertEquals(0, ex.queueSize());
  }

  @Test
  public void stopInterruptsRunningJobs() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    occupyTheWorker(ex, 30000);

    long start = System.currentTimeMillis();
    ex.stop();
    long took = System.currentTimeMillis() - start;

    // the orderly shutdown() waits MILLIS_TO_DIE for the sleeping job before it forces anything,
    // so stopping an app with a long job used to take 12s per lane instead of interrupting it
    assertTrue("stop took " + took + "ms, it should have interrupted the running job", took < 5000);
  }

  @Test
  public void restartClearsQueueAndFutures() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    occupyTheWorker(ex, 200);

    var queued = new MarkJob(2, 0);
    ex.submit(queued);

    ex.stop();
    ex.start();

    // the queued job was discarded, not drained onto a worker on the way out
    assertEquals(List.of(1), MarkJob.RAN);
    // no phantoms of the discarded job survive the restart
    assertTrue(ex.getQueue().isEmpty());
    assertEquals(0, ex.queueSize());
    assertFalse(ex.exists(queued.getKey()));
    assertNull(ex.getJob(queued.getKey()));
    // so an identical job is not rejected as a duplicate of one that will never run
    ex.submit(new MarkJob(2, 0));
    awaitIdle(ex);
    ex.stop();
  }

  @Test
  public void pausedJobsDoNotRunAndResumeLater() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    var running = occupyTheWorker(ex, 100);

    ex.pause();
    assertTrue(ex.isPaused());
    ex.submit(new MarkJob(2, 0));
    ex.submit(new MarkJob(3, 0));

    // the job that was already running is left to finish, so the executor quiesces
    assertTrue(ex.awaitQuiesced(10, TimeUnit.SECONDS));
    assertEquals(JobStatus.FINISHED, running.getStatus());
    // but nothing new starts, however long we wait
    TimeUnit.MILLISECONDS.sleep(200);
    assertEquals(List.of(1), MarkJob.RAN);
    // and the queue is kept rather than discarded - this is the difference to stop()
    assertEquals(2, ex.getQueue().size());

    ex.resume();
    assertFalse(ex.isPaused());
    awaitIdle(ex);
    assertEquals(Set.of(1, 2, 3), new HashSet<>(MarkJob.RAN));
    ex.stop();
  }

  @Test
  public void pausedExecutorStillAcceptsSubmissions() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    ex.pause();

    // a maintenance window must not cost users their requests, so submits are queued rather than rejected
    ex.submit(new MarkJob(7, 0));
    assertEquals(1, ex.getQueue().size());
    assertTrue(ex.awaitQuiesced(10, TimeUnit.SECONDS));
    assertTrue(MarkJob.RAN.isEmpty());

    ex.resume();
    awaitIdle(ex);
    assertEquals(List.of(7), MarkJob.RAN);
    ex.stop();
  }

  @Test
  public void quiescedWaitsForTheRunningJobOnly() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    occupyTheWorker(ex, 400);
    ex.submit(new MarkJob(2, 0));
    ex.pause();

    // still running, so not quiesced yet
    assertFalse(ex.isQuiesced());
    assertTrue(ex.awaitQuiesced(10, TimeUnit.SECONDS));
    // queued work is deliberately not part of the question - it is held back, not lost
    assertFalse(ex.getQueue().isEmpty());
    ex.stop();
  }

  @Test
  public void stopReleasesWorkersParkedOnThePauseGate() throws Exception {
    MarkJob.RAN.clear();
    var ex = singleThreaded();
    ex.start();
    ex.pause();
    var parked = new MarkJob(1, 0);
    ex.submit(parked);
    awaitTakenFromQueue(ex);

    // a worker takes the job and parks on the gate; stop() has to let it go or it would wait MILLIS_TO_DIE
    long start = System.currentTimeMillis();
    ex.stop();
    long took = System.currentTimeMillis() - start;
    assertTrue("stop took " + took + "ms with a worker parked on the pause gate", took < 5000);
    // and letting it go must not start the job it holds, only for shutdownNow to interrupt it
    assertTrue(MarkJob.RAN.isEmpty());
    assertEquals(JobStatus.CANCELED, parked.getStatus());
  }

  /**
   * A job that asks to be resubmitted keeps its WAITING row when the executor stops, so the next start finds it among
   * the stale jobs. Other queued jobs are still cancelled. A blue-green deploy used to cancel every queued sector sync,
   * and the stale job handler that should have resubmitted them never saw one.
   */
  @Test
  public void stopKeepsResubmittableJobsWaiting() throws Exception {
    MarkJob.RAN.clear();
    Map<UUID, List<JobStatus>> persisted = new ConcurrentHashMap<>();
    var ex = persistingExecutor(1, persisted);
    occupyTheWorker(ex, 300);
    var kept = new ResubmitJob(2);
    var cancelled = new MarkJob(3, 0);
    ex.submit(kept);
    ex.submit(cancelled);

    ex.stop();

    assertEquals(List.of(1), MarkJob.RAN);
    assertEquals(JobStatus.WAITING, kept.getStatus());
    // only the WAITING row written on submit, nothing that would hide it from the next start
    assertEquals(List.of(JobStatus.WAITING), persisted.get(kept.getKey()));
    // its upfront state is still cleaned up, as for any job that never ran
    assertTrue(kept.cleanedUp);
    assertEquals(JobStatus.CANCELED, cancelled.getStatus());
    assertEquals(JobStatus.CANCELED, persisted.get(cancelled.getKey()).getLast());
  }

  /**
   * The same for a resubmittable job a worker already holds on the pause gate: it stays waiting and never runs.
   */
  @Test
  public void stopKeepsParkedResubmittableJobsWaiting() throws Exception {
    MarkJob.RAN.clear();
    Map<UUID, List<JobStatus>> persisted = new ConcurrentHashMap<>();
    var ex = persistingExecutor(1, persisted);
    ex.pause();
    var kept = new ResubmitJob(1);
    ex.submit(kept);
    awaitTakenFromQueue(ex);

    ex.stop();

    assertTrue(MarkJob.RAN.isEmpty());
    assertEquals(JobStatus.WAITING, kept.getStatus());
    assertEquals(List.of(JobStatus.WAITING), persisted.get(kept.getKey()));
  }

  static class ResubmitJob extends MarkJob {
    volatile boolean cleanedUp;

    ResubmitJob(int num) {
      super(num, 0);
    }

    @Override
    public boolean resubmitAfterStop() {
      return true;
    }

    @Override
    protected void onStopBeforeStart() {
      cleanedUp = true;
    }
  }

  /**
   * Gives the idle single worker time to take the submitted job onto the pause gate. ThreadPoolExecutor hands the
   * first task of a new worker over directly, and the executor's queue API counts a parked task as queued on
   * purpose, so there is nothing to poll for.
   */
  private void awaitTakenFromQueue(JobExecutor ex) throws InterruptedException {
    TimeUnit.MILLISECONDS.sleep(200);
  }

  @Test
  public void pauseIsIdempotent() throws Exception {
    var ex = singleThreaded();
    ex.start();
    ex.pause();
    ex.pause();
    assertTrue(ex.isPaused());
    ex.resume();
    ex.resume();
    assertFalse(ex.isPaused());
    ex.stop();
  }
}
