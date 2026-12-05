package life.catalogue.release;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.OutboxEntry;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.OutboxType;
import life.catalogue.concurrent.BackgroundJob;
import life.catalogue.concurrent.DatasetLock;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.doi.service.DoiConfig;
import life.catalogue.outbox.RetryLaterException;

import java.util.Set;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

class ReleasePublishedHandlerTest {
  static final int KEY = 3001;

  static OutboxEntry entry() {
    var e = new OutboxEntry();
    e.setId(7L);
    e.setType(OutboxType.RELEASE_PUBLISHED);
    e.setKey(String.valueOf(KEY));
    e.setParams(ApiModule.MAPPER.createObjectNode().put("releaseKey", KEY));
    e.setCreatedBy(101);
    return e;
  }

  static Dataset release(boolean privat) {
    var d = new Dataset();
    d.setKey(KEY);
    d.setSourceKey(1000);
    d.setOrigin(DatasetOrigin.RELEASE);
    d.setPrivat(privat);
    return d;
  }

  static SqlSessionFactory factory(Dataset d) {
    var dm = mock(DatasetMapper.class);
    when(dm.get(KEY)).thenReturn(d);
    var session = mock(SqlSession.class);
    when(session.getMapper(DatasetMapper.class)).thenReturn(dm);
    var factory = mock(SqlSessionFactory.class);
    when(factory.openSession()).thenReturn(session);
    when(factory.openSession(anyBoolean())).thenReturn(session);
    return factory;
  }

  static ReleasePublishedHandler handler(Dataset d, JobExecutor executor) {
    return new ReleasePublishedHandler(new ReleaseConfig(), null, new DoiConfig(), factory(d), null, null, executor);
  }

  @AfterEach
  void unlock() {
    DatasetLock.holders(KEY).forEach(DatasetLock::unlockAll);
  }

  /**
   * The release is locked from the submission of its job on, so a release of the project started while the job is still
   * queued waits for the archiving too. A job cancelled before it ever ran releases it again.
   */
  @Test
  void locksReleaseUntilArchived() {
    var executor = mock(JobExecutor.class);
    when(executor.hasStarted()).thenReturn(true);
    handler(release(false), executor).handle(entry());
    var job = ArgumentCaptor.forClass(BackgroundJob.class);
    verify(executor).submit(job.capture());
    var pj = (PublishReleaseJob) job.getValue();
    assertEquals(Set.of(pj.getKey()), DatasetLock.holders(KEY));
    assertEquals(DatasetLock.Mode.SHARED, DatasetLock.isLocked(KEY).orElseThrow());

    pj.onCancelBeforeStart();
    assertTrue(DatasetLock.holders(KEY).isEmpty());
  }

  @Test
  void unlocksRejectedJob() {
    var executor = mock(JobExecutor.class);
    when(executor.hasStarted()).thenReturn(true);
    doThrow(new IllegalArgumentException("is queued already")).when(executor).submit(any());
    assertThrows(IllegalArgumentException.class, () -> handler(release(false), executor).handle(entry()));
    assertTrue(DatasetLock.holders(KEY).isEmpty());
  }

  @Test
  void jobUnlocksWhatItDoesNotPublish() throws Exception {
    var job = new PublishReleaseJob(KEY, 101, new ReleaseConfig(), null, new DoiConfig(), factory(release(true)), null, null, null);
    job.lockRelease();
    job.execute();
    assertTrue(DatasetLock.holders(KEY).isEmpty());
  }

  @Test
  void submitsPublishJob() {
    var executor = mock(JobExecutor.class);
    when(executor.hasStarted()).thenReturn(true);
    handler(release(false), executor).handle(entry());
    var job = ArgumentCaptor.forClass(BackgroundJob.class);
    verify(executor).submit(job.capture());
    assertInstanceOf(PublishReleaseJob.class, job.getValue());
    assertEquals(KEY, job.getValue().datasetKey());
    assertEquals(101, job.getValue().getUserKey());
  }

  @Test
  void waitsForExecutor() {
    var executor = mock(JobExecutor.class);
    when(executor.hasStarted()).thenReturn(false);
    assertThrows(RetryLaterException.class, () -> handler(release(false), executor).handle(entry()));
    verify(executor, never()).submit(any());
  }

  @Test
  void skipsWhatIsNoPublicRelease() {
    var executor = mock(JobExecutor.class);
    when(executor.hasStarted()).thenReturn(true);
    // made private again
    handler(release(true), executor).handle(entry());
    // gone
    handler(null, executor).handle(entry());
    // deleted
    var deleted = release(false);
    deleted.setDeleted(java.time.LocalDateTime.now());
    handler(deleted, executor).handle(entry());
    verify(executor, never()).submit(any());
  }
}
