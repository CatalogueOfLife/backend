package life.catalogue.resources;

import life.catalogue.api.model.DOI;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.DatasetSimple;
import life.catalogue.api.model.User;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.DatasetDao;
import life.catalogue.junit.DatasetInfoCacheMockRule;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * GET /dataset/simple?id= must not hand out private datasets the user cannot read, see #1643.
 * They are answered like an unknown key, with a null entry, so the result still lines up with the requested ids.
 */
public class DatasetResourceTest {
  static final int PUBLIC = 10;
  static final int PROJECT = 11;
  static final int RELEASE = 12;
  static final int UNKNOWN = 13;

  @Rule
  public final DatasetInfoCacheMockRule infoCache = new DatasetInfoCacheMockRule()
    .put(PUBLIC, DatasetOrigin.EXTERNAL, null)
    .put(PROJECT, DatasetOrigin.PROJECT, null)
    .put(RELEASE, DatasetOrigin.RELEASE, PROJECT);

  DatasetResource resource;
  DatasetDao dao;
  DatasetSimple pub;
  DatasetSimple project;
  DatasetSimple release;
  final List<Integer> keys = List.of(PUBLIC, PROJECT, RELEASE, UNKNOWN);

  @Before
  public void setup() {
    pub = simple(PUBLIC, false);
    project = simple(PROJECT, true);
    release = simple(RELEASE, true);
    dao = mock(DatasetDao.class);
    when(dao.listSimple(keys)).thenReturn(Arrays.asList(pub, project, release, null));
    resource = new DatasetResource(mock(SqlSessionFactory.class), mock(JobExecutor.class), dao);
  }

  private static DatasetSimple simple(int key, boolean privat) {
    var d = new DatasetSimple();
    d.setKey(key);
    d.setPrivat(privat);
    return d;
  }

  @Test
  public void simpleHidesPrivateDatasets() {
    assertEquals(Arrays.asList(pub, null, null, null), resource.projectSourceSimple(keys, Optional.empty()));

    var stranger = new User();
    stranger.setKey(100);
    assertEquals(Arrays.asList(pub, null, null, null), resource.projectSourceSimple(keys, Optional.of(stranger)));

    // a project reviewer reads the project and its releases
    var reviewer = new User();
    reviewer.setKey(101);
    reviewer.addDatasetRole(User.Role.REVIEWER, PROJECT);
    assertEquals(Arrays.asList(pub, project, release, null), resource.projectSourceSimple(keys, Optional.of(reviewer)));

    var admin = new User();
    admin.setKey(102);
    admin.addRole(User.Role.ADMIN);
    assertEquals(Arrays.asList(pub, project, release, null), resource.projectSourceSimple(keys, Optional.of(admin)));
  }

  /**
   * Only admins may create releases or datasets claiming a source or GBIF key, see gbif/informatics#85 (B7).
   */
  @Test
  public void createRestricted() {
    var user = new User();
    user.setKey(100);
    var admin = new User();
    admin.setKey(102);
    admin.addRole(User.Role.ADMIN);

    for (DatasetOrigin o : new DatasetOrigin[]{null, DatasetOrigin.EXTERNAL, DatasetOrigin.PROJECT}) {
      DatasetResource.assertCreatable(dataset(o, null, null), user);
    }
    for (DatasetOrigin o : new DatasetOrigin[]{DatasetOrigin.RELEASE, DatasetOrigin.XRELEASE}) {
      assertThrows(IllegalArgumentException.class, () -> DatasetResource.assertCreatable(dataset(o, null, null), user));
      DatasetResource.assertCreatable(dataset(o, PROJECT, null), admin);
    }
    assertThrows(IllegalArgumentException.class, () -> DatasetResource.assertCreatable(dataset(DatasetOrigin.EXTERNAL, PROJECT, null), user));
    assertThrows(IllegalArgumentException.class, () -> DatasetResource.assertCreatable(dataset(DatasetOrigin.EXTERNAL, null, UUID.randomUUID()), user));
    DatasetResource.assertCreatable(dataset(DatasetOrigin.EXTERNAL, null, UUID.randomUUID()), admin);
  }

  /**
   * An editor can change the metadata of a dataset, but not the keys and DOIs that are managed for it.
   */
  @Test
  public void updateKeepsManagedFields() {
    var stored = dataset(DatasetOrigin.EXTERNAL, null, UUID.randomUUID());
    stored.setGbifPublisherKey(UUID.randomUUID());
    stored.setDoi(DOI.test("d10"));
    stored.setVersionDoi(DOI.test("d10.1"));
    when(dao.get(PUBLIC)).thenReturn(stored);
    when(dao.update(any(Dataset.class), anyInt())).thenReturn(1);

    var editor = new User();
    editor.setKey(100);
    editor.addDatasetRole(User.Role.EDITOR, PUBLIC);
    var admin = new User();
    admin.setKey(102);
    admin.addRole(User.Role.ADMIN);

    // given or missing
    for (Dataset d : List.of(changed(), dataset(DatasetOrigin.EXTERNAL, null, null))) {
      d.setTitle("New title");
      clearInvocations(dao);
      resource.update(PUBLIC, d, editor);
      verify(dao).update(d, 100);
      assertEquals("New title", d.getTitle());
      assertEquals(stored.getGbifKey(), d.getGbifKey());
      assertEquals(stored.getGbifPublisherKey(), d.getGbifPublisherKey());
      assertEquals(stored.getDoi(), d.getDoi());
      assertEquals(stored.getVersionDoi(), d.getVersionDoi());
      assertNull(d.getDeleted());
    }

    // admins may correct them
    var d = changed();
    final UUID gbifKey = d.getGbifKey();
    resource.update(PUBLIC, d, admin);
    verify(dao).update(d, 102);
    assertEquals(gbifKey, d.getGbifKey());
    assertEquals(DOI.test("other"), d.getDoi());
  }

  private static Dataset changed() {
    var d = dataset(DatasetOrigin.EXTERNAL, null, UUID.randomUUID());
    d.setGbifPublisherKey(UUID.randomUUID());
    d.setDoi(DOI.test("other"));
    d.setVersionDoi(DOI.test("other.1"));
    d.setDeleted(LocalDateTime.now());
    return d;
  }

  /**
   * The keys of private datasets are only listed for those who can read them.
   */
  @Test
  public void listAllKeys() {
    var req = new DatasetSearchRequest();
    var user = new User();
    user.setKey(100);
    resource.listAllKeys(req, Optional.empty());
    verify(dao).searchKeys(req, null);
    resource.listAllKeys(req, Optional.of(user));
    verify(dao).searchKeys(req, 100);
  }

  private static Dataset dataset(DatasetOrigin origin, Integer sourceKey, UUID gbifKey) {
    var d = new Dataset();
    d.setOrigin(origin);
    d.setSourceKey(sourceKey);
    d.setGbifKey(gbifKey);
    return d;
  }
}
