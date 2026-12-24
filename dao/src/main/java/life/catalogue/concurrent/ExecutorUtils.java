package life.catalogue.concurrent;

import java.util.concurrent.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *
 */
public class ExecutorUtils {
  private static final Logger LOG = LoggerFactory.getLogger(ExecutorUtils.class);
  
  // milliseconds to wait during shutdown before forcing a shutdown
  public static final int MILLIS_TO_DIE = 12000;


  /**
   * @return an already started non daemon thread running the given task
   */
  public static Thread runInNewThread(Runnable task) {
    return runInNewThread(task, task.getClass().getSimpleName() + "-Runner");
  }

  public static Thread runInNewThread(Runnable task, String threadName) {
    return runInNewThread(task, (r) -> {
      Thread t = new Thread(r);
      t.setName(threadName);
      t.setDaemon(false);
      t.setPriority(Thread.NORM_PRIORITY);
      return t;
    });
  }
  public static Thread runInNewThread(Runnable task, ThreadFactory threadFactory) {
    var t = threadFactory.newThread(task);
    t.start();
    return t;
  }

  public static ExecutorService newCachedThreadPool(int maximumPoolSize, ThreadFactory threadFactory) {
    return newCachedThreadPool(maximumPoolSize,2*maximumPoolSize, threadFactory);
  }

  /**
   * Creates a thread pool that creates new threads as needed up to the given maximum, but
   * will reuse previously constructed threads when they are available, and uses the provided
   * ThreadFactory to create new threads when needed. A blocking queue of given size is used, but otherwise
   * additional tasks are executed in the caller thread and never discarded or rejected.
   *
   * @param threadFactory the factory to use when creating new threads
   * @param maximumPoolSize maximum number of thread to create in the pool
   * @param queueSize size of the queue before the calling thread will run submitted tasks
   * @return the newly created thread pool
   */
  public static ExecutorService newCachedThreadPool(int maximumPoolSize, int queueSize, ThreadFactory threadFactory) {
    return new ThreadPoolExecutor(0, maximumPoolSize,
      30L, TimeUnit.SECONDS,
      new LinkedBlockingQueue<>(queueSize),
      threadFactory, new ThreadPoolExecutor.CallerRunsPolicy());
  }

  /**
   * Shutdown executor and wait until all jobs are done no matter how long it takes.
   * (actually waits for one month at most).
   * If the waiting thread is interrupted, the executor is stopped and the interrupt flag of the thread stays set,
   * so check it before relying on all jobs being done.
   */
  public static void shutdown(ExecutorService exec) {
    shutdown(exec, 31, TimeUnit.DAYS);
  }
  
  public static void shutdown(ExecutorService exec, int timeout, TimeUnit unit) {
    try {
      LOG.info("attempt to shutdown executor within {} {}", timeout, unit);
      exec.shutdown();
      if (exec.awaitTermination(timeout, unit)) {
        LOG.info("shutdown succeeded orderly");
      } else {
        forceShutdown(exec);
      }
      
    } catch (InterruptedException e) {
      LOG.info("executor shutdown interrupted, force immediate shutdown");
      // give the running tasks the time to notice, the caller mostly cleans up what they work on
      shutdownNow(exec, MILLIS_TO_DIE, TimeUnit.MILLISECONDS);
      // whoever interrupted us wants the calling thread to stop, not only its executor
      Thread.currentThread().interrupt();
    }
  }
  
  private static void forceShutdown(ExecutorService exec) {
    int count = exec.shutdownNow().size();
    LOG.warn("forced shutdown, discarding {} queued tasks", count);
  }

  /**
   * Stops the executor from starting any further queued task, interrupts the running ones and then waits
   * for them to end. Unlike {@link #shutdown(ExecutorService, int, TimeUnit)} the timeout is time granted to
   * the <em>running</em> tasks to notice their interrupt, not a window in which the pool keeps starting
   * queued ones - the orderly shutdown() drains its work queue and so ends up launching more work, not less.
   *
   * @return true if all running tasks ended within the timeout
   */
  public static boolean shutdownNow(ExecutorService exec, int timeout, TimeUnit unit) {
    int discarded = exec.shutdownNow().size();
    if (discarded > 0) {
      LOG.warn("Discarded {} queued tasks on shutdown", discarded);
    }
    try {
      if (exec.awaitTermination(timeout, unit)) {
        return true;
      }
      LOG.warn("Executor still had running tasks after {} {}", timeout, unit);
    } catch (InterruptedException e) {
      LOG.info("Interrupted while waiting for the executor to shut down");
      Thread.currentThread().interrupt();
    }
    return false;
  }
}
