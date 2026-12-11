package com.gmweb.questions;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.questions.QuestionContract.*;
import com.gmweb.service.OutboxWorker;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Persistence, HTTP validation and real authorization; external planning/execution isolated here. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:questions;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=8000",
    "app.auth.rate-limit=1000", "app.data-platform.query.max-save-version=2"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class QuestionApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired ZoneRepository zones;
  @Autowired PasswordEncoder encoder;
  @Autowired TeamRepository teams;
  @Autowired TeamMemberRepository members;
  @Autowired FieldPolicyRepository policies;
  @Autowired TenantRepository tenants;
  @Autowired DatasetQuestionRepository questions;
  @Autowired QuestionFavoriteRepository favorites;
  @Autowired QuestionVisualizationRepository visualizations;
  @Autowired CommandDefinitionRepository commandDefinitions;
  @Autowired OutboxWorker outbox;
  @Autowired JdbcTemplate jdbc;
  @Autowired javax.sql.DataSource database;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetQueryService executor;
  private String admin, owner, reader, outsider;
  private long game, dataset, grant, readerGrant;
  private final PreviewRequest definition = new PreviewRequest(new Context(null, null, null, null),
      List.of("name"), List.of(), List.of(), 20);
  /** Aggregated counterpart: one declared group and two metrics (record count and a balance sum). */
  private final Aggregation aggregation = new Aggregation(List.of("name"),
      List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null),
          new Aggregation.Metric(Aggregation.Operation.SUM, "balance")));
  private final PreviewRequest aggregatedDefinition = new PreviewRequest(new Context(null, null, null, null),
      List.of("name"), List.of(), List.of(), 20, aggregation);
  private final ScopePolicy any = new ScopePolicy(Map.of());

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("admin-" + suffix, "ADMIN"); owner = login("owner-" + suffix, "OPERATOR");
    reader = login("reader-" + suffix, "OPERATOR"); outsider = login("outsider-" + suffix, "OPERATOR");
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(suffix); project.setName("Questions");
    game = games.save(project).getId();
    dataset = call(post("/api/data-platform/datasets"), new DatasetForm(game, "players", "Players",
        List.of(new Field("name", ValueType.STRING, false), new Field("balance", ValueType.DECIMAL, false)), 0), admin, 200).path("id").asLong();
    grant = grant("owner-" + suffix); readerGrant = grant("reader-" + suffix);
    when(planner.prepare(eq(dataset), any())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      var stamp = new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L));
      if (request.filterGroup() != null) stamp = stamp.withQueryDefinitionVersion(DatasetQueryPlanner.NESTED_GROUP_VERSION);
      else if (request.hasRelativeTime()) stamp = stamp.withQueryDefinitionVersion(DatasetQueryPlanner.RELATIVE_TIME_VERSION);
      return new DatasetQueryPlanner.Prepared(null, null, null, new PreviewPlan(dataset, "Players", "MYSQL", "Default",
          request.context(), request.limit(), 1_000_000, 10, 0, "PREVIEW_ONLY", stamp, List.of()));
    });
    when(executor.readPinned(eq(dataset), any(), any(), anyString()))
        .thenReturn(new ReadResult(List.of(new Field("name", ValueType.STRING, false)), List.of(Map.of("name", "Ada")), false, "COMPLETE", 1));
  }

  @Test void rolloutSaveGateLeavesExistingQuestionsRunnable() throws Exception {
    long id = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    var condition = new Filter("name", Operator.EQ, "Ada");
    var newerGroup = new ConditionGroup(ConditionGroup.Logic.NESTED_OR,
        List.of(condition), List.of(), "name");
    var newer = new PreviewRequest(definition.context(), definition.fields(), List.of(), List.of(), 20, null, newerGroup);
    call(post("/api/data-platform/questions"), form("New version", Visibility.PRIVATE, null, 0, newer), owner, 409);
    call(put(path(id)), form("Upgrade", Visibility.PRIVATE, null, 0, newer), owner, 409);
    assertThat(call(get(path(id)), null, owner, 200).path("version").asLong()).isZero();
    assertThat(call(post(path(id) + "/run"), Map.of("version", 0), owner, 200).path("rows").get(0).path("name").asText())
        .isEqualTo("Ada");
  }

  @Test void savedQueryDrilldownForwardsTheReceiptWithTheVersionedDefinition() throws Exception {
    long id = call(post("/api/data-platform/questions"),
        form("Grouped report", Visibility.PRIVATE, null, 0, aggregatedDefinition), owner, 200).path("id").asLong();
    when(executor.drilldown(eq(dataset), any(), any(), any(), eq("preview-receipt"), anyString()))
        .thenReturn(new ReadResult(List.of(new Field("name", ValueType.STRING, false)),
            List.of(Map.of("name", "Ada")), false, "COMPLETE", 1));

    var body = Map.of("version", 0, "group", Map.of("name", "Ada"), "drilldownToken", "preview-receipt");
    var result = call(post(path(id) + "/drilldown"), body, owner, 200);

    assertThat(result.path("rows").get(0).path("name").asText()).isEqualTo("Ada");
    verify(executor).drilldown(eq(dataset), eq(aggregatedDefinition), any(), eq(Map.of("name", "Ada")),
        eq("preview-receipt"), anyString());
  }

  @Test void persistsCopiesUpdatesSearchesAndProtectsOptimisticVersions() throws Exception {
    JsonNode saved = save(Visibility.PRIVATE, null, owner);
    long id = saved.path("id").asLong();
    assertThat(saved.path("editable").asBoolean()).isTrue();
    assertThat(call(get(path(id)), null, owner, 200).path("definition").path("fields").get(0).asText()).isEqualTo("name");
    JsonNode copy = call(post("/api/data-platform/questions"), form("Copy", Visibility.PRIVATE, null, 0), owner, 200);
    assertThat(copy.path("id").asLong()).isNotEqualTo(id);
    JsonNode updated = call(put(path(id)), form("Updated", Visibility.PROJECT, null, 0), owner, 200);
    assertThat(updated.path("version").asLong()).isEqualTo(1);
    call(put(path(id)), form("Stale", Visibility.PRIVATE, null, 0), owner, 409);
    call(post(path(id) + "/run"), Map.of("version", 0), owner, 409);
    call(delete(path(id)).param("version", "0"), null, owner, 409);
    JsonNode catalog = call(get("/api/data-platform/questions").param("gameId", "" + game).param("search", "Updated"), null, owner, 200);
    assertThat(catalog.path("items").size()).isEqualTo(1);
    assertThat(call(post(path(id) + "/run"), Map.of("version", 1), reader, 200).path("rows").get(0).path("name").asText()).isEqualTo("Ada");
  }

  @Test void directoryPagesAndContinuationOnlyDescribeReadableQuestions() throws Exception {
    long shared = save(Visibility.PROJECT, null, owner).path("id").asLong();
    for (int i = 0; i < 31; i++) {
      jdbc.update("""
          insert into dataset_questions
            (tenant_id,game_id,dataset_id,owner_id,name,visibility,definition_json,stamp_json,version,created_at,updated_at)
          select tenant_id,game_id,dataset_id,owner_id,name,'PRIVATE',definition_json,stamp_json,0,created_at,updated_at
          from dataset_questions where id=?""", shared);
    }
    String url = "/api/data-platform/questions?gameId=" + game;
    var visible = call(get(url), null, reader, 200);
    assertThat(visible.path("items")).hasSize(1);
    assertThat(visible.path("items").get(0).path("id").asLong()).isEqualTo(shared);
    assertThat(visible.path("hasMore").asBoolean()).isFalse();
    var first = call(get(url), null, owner, 200);
    assertThat(first.path("items")).hasSize(30);
    assertThat(first.path("hasMore").asBoolean()).isTrue();
    var last = first.path("items").get(29);
    var second = call(get(url).param("page", "1"), null, owner, 200);
    var seek = call(get(url).param("page", "1").param("beforeTime", last.path("updatedAt").asText())
        .param("beforeId", last.path("id").asText()), null, owner, 200);
    assertThat(seek).isEqualTo(second);
    assertThat(seek.path("items")).hasSize(2);
    assertThat(seek.path("hasMore").asBoolean()).isFalse();
    call(get(url).param("beforeId", "1"), null, owner, 400);
    jdbc.update("update dataset_questions set visibility='PROJECT' where game_id=?", game);
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    var revoked = call(get(url), null, reader, 200);
    assertThat(revoked.path("items")).isEmpty();
    assertThat(revoked.path("hasMore").asBoolean()).isFalse();
  }

  @Test void managementDirectoryDisclosesOnlyObjectMetadataWithoutDataAccess() throws Exception {
    long id = call(post("/api/data-platform/questions"), form("Report 100%_!", Visibility.PROJECT, null, 0), owner, 200)
        .path("id").asLong();
    long hidden = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    var search = "/api/data-platform/questions/directory?gameId=" + game;
    var visible = call(get(search).param("visibility", "PROJECT").param("search", "%_!"), null, reader, 200);
    assertThat(visible.path("items")).hasSize(1);
    assertThat(visible.path("hasMore").asBoolean()).isFalse();
    var metadata = visible.path("items").get(0);
    assertThat(metadata.path("id").asLong()).isEqualTo(id);
    assertThat(metadata.path("available").asBoolean()).isFalse();
    assertThat(metadata.has("definition")).isFalse();
    var detail = call(get(path(id) + "/management"), null, reader, 200);
    assertThat(detail.path("question").isNull()).isTrue();
    assertThat(detail.path("summary")).isEqualTo(metadata);
    call(get(path(hidden) + "/management"), null, reader, 403);
    call(get(path(id)), null, reader, 403);
    call(post(path(id) + "/run"), Map.of("version", 0), reader, 403);
    call(put(path(id) + "/sharing"), new Sharing(0L, Visibility.PRIVATE, null), reader, 403);
    assertThat(call(get("/api/data-platform/read/workspace-games").param("includeReports", "true"), null, reader, 200))
        .anyMatch(item -> item.path("id").asLong() == game);

    call(delete("/api/data-platform/grants/" + grant), null, admin, 200);
    var revoked = call(put(path(id) + "/sharing"), new Sharing(0L, Visibility.PRIVATE, null), owner, 200);
    assertThat(revoked.path("summary").path("version").asLong()).isEqualTo(1L);
    call(get(path(id) + "/management"), null, reader, 403);
    assertThat(call(get(search), null, reader, 200).path("items")).isEmpty();
  }

  @Test void retriesWritesAndCopiesTheAuthorizedVersionWithoutSharingOrDuplicates() throws Exception {
    var key = "report-create-" + UUID.randomUUID();
    var form = form("Original", Visibility.PROJECT, null, 0, aggregatedDefinition);
    String questionsApi = "/api/data-platform/questions";
    var source = call(post(questionsApi).header("Idempotency-Key", key), form, owner, 200);
    var replay = call(post(questionsApi).header("Idempotency-Key", key), form, owner, 200);
    assertThat(replay.path("id")).isEqualTo(source.path("id"));
    assertThat(replay.path("version")).isEqualTo(source.path("version"));
    assertThat(replay.path("definition")).isEqualTo(source.path("definition"));
    call(post(questionsApi).header("Idempotency-Key", key), form("Other", Visibility.PROJECT, null, 0), owner, 409);
    long id = source.path("id").asLong();
    var line = new Visualization("line", "name", "__gm_metric_1");
    call(put(path(id) + "/visualization/shared"), line, owner, 200);
    var copyKey = "report-copy-" + UUID.randomUUID();
    var formCopy = new Copy(0L, "Independent copy");
    var copy = call(post(path(id) + "/copy").header("Idempotency-Key", copyKey), formCopy, reader, 200);
    var copyId = copy.path("id").asLong();
    assertThat(copyId).isNotEqualTo(id);
    assertThat(copy.path("owner").asText()).isEqualTo(user(reader).getUsername());
    assertThat(copy.path("visibility").asText()).isEqualTo("PRIVATE");
    assertThat(copy.path("definition")).isEqualTo(source.path("definition"));
    assertThat(copy.path("visualization")).isEqualTo(json.valueToTree(line));
    assertThat(copy.path("sharedVisualization").isNull()).isTrue();
    assertThat(call(post(path(id) + "/copy").header("Idempotency-Key", copyKey), formCopy, reader, 200)
        .path("id").asLong()).isEqualTo(copyId);
    call(post(path(id) + "/copy").header("Idempotency-Key", copyKey), new Copy(0L, "Changed"), reader, 409);

    var update = form("Renamed", Visibility.PRIVATE, null, 0, aggregatedDefinition);
    var updateKey = "report-update-" + UUID.randomUUID();
    assertThat(call(put(path(id)).header("Idempotency-Key", updateKey), update, owner, 200).path("version").asLong()).isOne();
    assertThat(call(put(path(id)).header("Idempotency-Key", updateKey), update, owner, 200).path("version").asLong()).isOne();
    call(post(path(id) + "/copy").header("Idempotency-Key", copyKey), formCopy, reader, 403);
    assertThat(call(get(path(copyId)), null, reader, 200).path("name").asText()).isEqualTo("Independent copy");
  }

  @Test void updateRequiresAnExplicitVersionEvenForTheFirstRevision() throws Exception {
    long id = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    ObjectNode update = json.valueToTree(form("No version", Visibility.PROJECT, null, 0));
    update.remove("version");
    call(put(path(id)), update, owner, 400);
    assertThat(call(get(path(id)), null, owner, 200).path("version").asLong()).isZero();
    // The create endpoint continues to accept a form without a version.
    assertThat(call(post("/api/data-platform/questions"), update, owner, 200).path("version").asLong()).isZero();
  }

  @Test void twoOverlappingUpdatesOfTheSameVersionCommitOneDefinitionAndOneAudit() throws Exception {
    long id = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    var prepared = planner.prepare(dataset, definition);
    var firstLocked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var plans = new AtomicInteger();
    doAnswer(invocation -> {
      if (plans.incrementAndGet() == 1) {
        firstLocked.countDown();
        if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("test did not release the first update");
      }
      return prepared;
    }).when(planner).prepare(eq(dataset), any());
    var threads = Executors.newFixedThreadPool(2);
    try {
      var first = threads.submit(() -> perform(put(path(id)), form("Winner", Visibility.PROJECT, null, 0), owner));
      assertThat(firstLocked.await(10, TimeUnit.SECONDS)).isTrue();
      var second = threads.submit(() -> perform(put(path(id)), form("Stale", Visibility.PRIVATE, null, 0), owner));
      await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
          SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS
          WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE '%logical_datasets%'
          """, Long.class) == 1);
      assertThat(second.isDone()).isFalse();
      release.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
      var stale = second.get(10, TimeUnit.SECONDS);
      assertThat(stale.getStatus()).isEqualTo(409);
      assertThat(json.readTree(stale.getContentAsString()).path("error").path("code").asText())
          .isEqualTo("QUESTION_VERSION_CONFLICT");
      assertThat(plans.get()).isEqualTo(1);
      var current = call(get(path(id)), null, owner, 200);
      assertThat(current.path("name").asText()).isEqualTo("Winner");
      assertThat(current.path("version").asLong()).isEqualTo(1);
      assertThat(current.path("visibility").asText()).isEqualTo("PROJECT");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action=? AND target=?", Long.class,
          "DATASET_QUESTION_SAVED", String.valueOf(id))).isEqualTo(2);
    } finally {
      release.countDown();
      threads.shutdownNow();
      assertThat(threads.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test void publishedPageUsesPinnedQueryAndEachViewersAccess() throws Exception {
    JsonNode question = save(Visibility.PROJECT, null, owner);
    long id = question.path("id").asLong();
    String pageRoute = "/custom/query-" + id;
    Map<String, Object> component = Map.of("id", "players", "type", "table",
        "dataSource", Map.of("type", "query", "id", id, "version", 0),
        "columns", List.of(Map.of("key", "name", "label", "Player")), "exportable", true);
    String pages = "/api/admin/config/page-definitions";
    JsonNode page = call(post(pages), Map.of("pageKey", "query-" + id, "moduleKey", "players", "name", "Players",
        "route", pageRoute, "configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(component)))),
        admin, 200);
    String config = pages + "/" + page.path("id").asLong();
    long release = call(post(config + "/publish").param("version", page.path("version").asText()), null, admin, 202)
        .path("id").asLong();
    outbox.processOnce();
    assertThat(call(get(config + "/releases/" + release), null, admin, 200).path("status").asText()).isEqualTo("SUCCEEDED");
    var published = call(get("/api/pages/by-route").param("route", pageRoute), null, reader, 200);
    assertThat(published.path("published").asBoolean()).isTrue();
    assertThat(json.readTree(published.path("configJson").asText()).path("components").get(0).path("exportable").asBoolean()).isTrue();
    assertThat(call(post(path(id) + "/run"), Map.of("version", 0), reader, 200).path("rows").get(0).path("name").asText())
        .isEqualTo("Ada");
    call(post(path(id) + "/run"), Map.of("version", 0), outsider, 403);
    call(put(path(id)), form("Updated", Visibility.PROJECT, null, 0), owner, 200);
    call(post(path(id) + "/run"), Map.of("version", 0), reader, 409);
    call(get("/api/pages/by-route").param("route", pageRoute), null, reader, 200);
  }

  @Test void privateAndProjectSharingNeverGrantDataOrEditingRights() throws Exception {
    long id = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    call(get(path(id)), null, reader, 403); call(get(path(id)), null, admin, 200);
    call(put(path(id)), form("Project", Visibility.PROJECT, null, 0), owner, 200);
    assertThat(call(get(path(id)), null, reader, 200).path("editable").asBoolean()).isFalse();
    call(get(path(id)), null, outsider, 403);
    call(put(path(id)), form("Hijack", Visibility.PRIVATE, null, 1), reader, 403);
    call(delete(path(id)).param("version", "1"), null, reader, 403);
    call(delete("/api/data-platform/grants/" + grant), null, admin, 200);
    call(get(path(id)), null, owner, 403);
    assertThat(call(get("/api/data-platform/questions").param("gameId", "" + game), null, outsider, 200).path("items")).isEmpty();
  }

  @Test void referenceCountsRequireCurrentReadAndEditRights() throws Exception {
    long id = save(Visibility.PROJECT, null, owner).path("id").asLong();
    call(get(path(id) + "/references"), null, owner, 200);
    call(get(path(id)), null, reader, 200);
    call(get(path(id) + "/references"), null, reader, 403);
    call(get(path(id) + "/references"), null, outsider, 403);
    call(delete("/api/data-platform/grants/" + grant), null, admin, 200);
    call(get(path(id) + "/references"), null, owner, 403);
  }

  @Test void queryOnlyWorkspaceExposesOnlyTheCurrentGrantAndItsExactZone() throws Exception {
    giveQueryOnlyPermissions(user(reader));
    call(get("/api/admin/platform/games"), null, reader, 403);
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    GameEnvironment allowed = environment("granted"), other = environment("other");
    Zone zone = zoneIn(allowed);
    zoneIn(other);
    var limited = new ScopePolicy(Map.of(ScopePolicy.Dimension.ZONE,
        new ScopePolicy.Selector(ScopePolicy.Mode.EXACT, zone.getId().toString())));
    var grant = call(post("/api/data-platform/grants"),
        new GrantForm(dataset, "USER", user(reader).getUsername(), limited), admin, 200);
    String read = "/api/data-platform/read";
    var games = call(get(read + "/workspace-games"), null, reader, 200);
    assertThat(games).hasSize(1);
    assertThat(games.get(0).path("id").asLong()).isEqualTo(game);
    assertThat(games.get(0).size()).isEqualTo(2);
    call(get(read + "/options").param("gameId", "" + otherGame()), null, reader, 403);
    var options = call(get(read + "/options").param("gameId", "" + game), null, reader, 200);
    assertThat(options.path("ENVIRONMENT")).hasSize(1);
    assertThat(options.path("ENVIRONMENT").get(0).path("value").asText()).isEqualTo(allowed.getId().toString());
    assertThat(options.path("ZONE")).hasSize(1);
    assertThat(options.path("ZONE").get(0).path("value").asText()).isEqualTo(zone.getId().toString());
    var catalog = post(read + "/catalog").param("gameId", "" + game);
    assertThat(call(catalog, new Context(allowed.getId(), null, null, zone.getId()), reader, 200)).hasSize(1);
    assertThat(call(catalog, new Context(other.getId(), null, null, null), reader, 200)).isEmpty();
    call(delete("/api/data-platform/grants/" + grant.path("id").asText()), null, admin, 200);
    assertThat(call(get(read + "/workspace-games"), null, reader, 200)).isEmpty();
    call(get(read + "/options").param("gameId", "" + game), null, reader, 403);
  }

  @Test void workspaceTeamGrantStopsContributingAfterMembershipIsDisabled() throws Exception {
    giveQueryOnlyPermissions(user(reader));
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    Team team = team(game);
    TeamMember membership = member(team, reader);
    call(post("/api/data-platform/grants"), new GrantForm(dataset, "TEAM", team.getId().toString(), any), admin, 200);
    assertThat(call(get("/api/data-platform/read/workspace-games"), null, reader, 200)).hasSize(1);
    membership.setEnabled(false);
    members.saveAndFlush(membership);
    assertThat(call(get("/api/data-platform/read/workspace-games"), null, reader, 200)).isEmpty();
  }

  @Test void datasetDocumentationHasIndependentVersionsAndCurrentFieldAndDatasetAccess() throws Exception {
    String config = "/api/data-platform/datasets/" + dataset + "/metadata";
    String read = "/api/data-platform/read/" + dataset + "/metadata";
    assertThat(call(get(config), null, admin, 200).path("version").asLong()).isZero();
    call(get(config), null, reader, 403);
    call(put(config), metadata(0, "普通读者不能写"), reader, 403);
    call(put(config), Map.of("documentation", Map.of("description", "缺版本")), admin, 400);
    call(put(config), Map.of("version", 0, "documentation", Map.of("fields",
        Map.of("unknown", Map.of("label", "无效字段")))), admin, 400);
    var saved = call(put(config), metadata(0, "运营说明"), admin, 200);
    assertThat(saved.path("version").asLong()).isEqualTo(1);
    assertThat(call(get("/api/data-platform/datasets").param("gameId", "" + game), null, admin, 200)
        .get(0).path("version").asLong()).isZero();
    assertThat(call(put(config), metadata(1, "运营说明"), admin, 200).path("version").asLong()).isEqualTo(1);
    call(put(config), metadata(0, "过期改动"), admin, 409);
    var available = call(post(read), definition.context(), reader, 200);
    assertThat(available.path("description").asText()).isEqualTo("运营说明");
    assertThat(available.path("fields").get(0).path("label").asText()).isEqualTo("角色名称");
    assertThat(available.path("fields").get(0).path("groupable").asBoolean()).isFalse();
    FieldPolicy blocked = new FieldPolicy(); blocked.setTenantId(1L); blocked.setResourceKind("dataset:" + dataset);
    blocked.setFieldName("name"); blocked.setViewPermission("users:manage"); policies.saveAndFlush(blocked);
    var filtered = call(post(read), definition.context(), reader, 200);
    assertThat(filtered.path("fields")).hasSize(1);
    assertThat(filtered.toString()).doesNotContain("角色名称", "授权字段说明");
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    call(post(read), definition.context(), reader, 403);
  }

  @Test void competingFirstDocumentationSavesUseOneVersionAndOneAudit() throws Exception {
    String path = "/api/data-platform/datasets/" + dataset + "/metadata";
    var threads = Executors.newFixedThreadPool(2);
    try (var lock = database.getConnection()) {
      lock.setAutoCommit(false);
      try (var statement = lock.prepareStatement("SELECT id FROM logical_datasets WHERE id=? FOR UPDATE")) {
        statement.setLong(1, dataset);
        try (var row = statement.executeQuery()) { assertThat(row.next()).isTrue(); }
      }
      var first = threads.submit(() -> perform(put(path), metadata(0, "说明一"), admin));
      var second = threads.submit(() -> perform(put(path), metadata(0, "说明二"), admin));
      try {
        await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
            SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS
            WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE '%logical_datasets%'
            """, Long.class) == 2);
      } finally {
        lock.commit();
      }
      assertThat(List.of(first.get(10, TimeUnit.SECONDS).getStatus(), second.get(10, TimeUnit.SECONDS).getStatus()))
          .containsExactlyInAnyOrder(200, 409);
      assertThat(call(get(path), null, admin, 200).path("version").asLong()).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action=? AND target=?", Long.class,
          "DATASET_DOCUMENTATION_SAVED", String.valueOf(dataset))).isEqualTo(1);
    } finally {
      threads.shutdownNow();
      assertThat(threads.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private Map<String, Object> metadata(long version, String description) {
    return Map.of("version", version, "documentation", Map.of("description", description,
        "fields", Map.of("name", Map.of("label", "角色名称", "description", "授权字段说明"))));
  }

  @Test void savedPresentationControlsParametersAndPreservesScopeAndDefaults() throws Exception {
    var request = parameterDefinition();
    var presentation = new Presentation(List.of("balance"), Map.of("__gm_metric_0", "有效角色数"));
    var view = new Visualization("bar", "name", "__gm_metric_0");
    JsonNode saved = call(post("/api/data-platform/questions"),
        new Form("Named metrics", "", dataset, request, Visibility.PROJECT, null, 0L, presentation, view), owner, 200);
    long id = saved.path("id").asLong();
    String run = path(id) + "/run";
    assertThat(saved.path("visualization").path("view").asText()).isEqualTo("bar");
    assertThat(saved.path("presentation").path("metricLabels").path("__gm_metric_0").asText()).isEqualTo("有效角色数");
    var shared = call(get(path(id)), null, reader, 200);
    assertThat(shared.path("visualization").isNull()).isTrue();
    assertThat(shared.path("presentation").path("runParameters").get(0).asText()).isEqualTo("balance");

    call(post(run), Map.of("version", 0, "parameters", Map.of("balance", "9007199254740993.25")), reader, 200);
    verify(executor).readPinned(eq(dataset), argThat(merged -> merged.context().equals(request.context())
        && merged.filters().get(0).value().equals("9007199254740993.25")
        && merged.filters().get(1).equals(request.filters().get(1))
        && merged.aggregation().equals(request.aggregation())), any(), anyString());
    assertThat(call(get(path(id)), null, reader, 200).path("definition").path("filters").get(0).path("value").asText())
        .isEqualTo("10");
    clearInvocations(executor);
    call(post(run), Map.of("parameters", Map.of("balance", 20)), reader, 400);
    call(post(run), Map.of("version", 0, "parameters", Map.of("name", "different")), reader, 400);
    call(post(run), Map.of("version", 0, "parameters", Map.of("balance", List.of("20"))), reader, 400);
    call(post(run), Map.of("version", 0, "parameters", Map.of("balance", "not decimal")), reader, 400);
    call(post(run), Map.of("version", 0, "parameters", Map.of("balance", 20)), outsider, 403);
    verifyNoInteractions(executor);
    call(put(path(id)), form("Legacy rename", Visibility.PROJECT, null, 0, request), owner, 200);
    var updated = call(get(path(id)), null, reader, 200);
    assertThat(updated.path("presentation")).isEqualTo(shared.path("presentation"));
    call(post(run), Map.of("version", 0, "parameters", Map.of("balance", 20)), reader, 409);
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    call(post(run), Map.of("version", 1, "parameters", Map.of("balance", 20)), reader, 403);
    verifyNoInteractions(executor);
  }

  @Test void malformedPresentationAndViewAreRejectedBeforeSaving() throws Exception {
    var request = parameterDefinition();
    var alias = new Presentation(List.of(), Map.of("__gm_metric_6", "Too far"));
    call(post("/api/data-platform/questions"),
        new Form("Bad alias", "", dataset, request, Visibility.PRIVATE, null, 0L, alias, null), owner, 400);
    var badView = new Visualization("line", "balance", "__gm_metric_0");
    call(post("/api/data-platform/questions"),
        new Form("Bad view", "", dataset, request, Visibility.PRIVATE, null, 0L, null, badView), owner, 400);
    var repeated = new PreviewRequest(request.context(), request.fields(), List.of(
        new Filter("balance", Operator.GT, "2"), new Filter("balance", Operator.LT, "40")), List.of(), 20);
    call(post("/api/data-platform/questions"), new Form("Ambiguous filter", "", dataset, repeated,
        Visibility.PRIVATE, null, 0L, new Presentation(List.of("balance"), Map.of()), null), owner, 400);
  }

  @Test void dashboardsExposeCustomMetricLabelsOnlyForAnAuthorizedPinnedQuery() throws Exception {
    var presentation = new Presentation(List.of(), Map.of("__gm_metric_0", "可见指标名"));
    var question = call(post("/api/data-platform/questions"), new Form("Grouped", "", dataset, parameterDefinition(),
        Visibility.PROJECT, null, 0L, presentation, null), owner, 200);
    long questionId = question.path("id").asLong();
    var draft = new DashboardContract.Form("Board", "", game, Visibility.PROJECT, null, 0,
        List.of(new DashboardContract.CardForm("Named card", questionId, null, new Visualization("bar", "name", "__gm_metric_0"))));
    long boardId = call(post("/api/data-platform/dashboards"), draft, owner, 200).path("id").asLong();
    String board = "/api/data-platform/dashboards/" + boardId;
    assertThat(call(get(board), null, reader, 200).path("cards").get(0).path("metricLabels").path("__gm_metric_0").asText())
        .isEqualTo("可见指标名");
    call(put(path(questionId)), form("Later revision", Visibility.PROJECT, null, 0, parameterDefinition()), owner, 200);
    assertThat(call(get(board), null, reader, 200).path("cards").get(0).path("metricLabels")).isEmpty();
    call(delete("/api/data-platform/grants/" + readerGrant), null, admin, 200);
    var redacted = call(get(board), null, reader, 200).path("cards").get(0);
    assertThat(redacted.path("state").asText()).isEqualTo("FORBIDDEN");
    assertThat(redacted.path("metricLabels").isNull()).isTrue();
  }

  private PreviewRequest parameterDefinition() {
    return new PreviewRequest(definition.context(), List.of("name", "balance"),
        List.of(new Filter("balance", Operator.GTE, "10"), new Filter("name", Operator.EQ, "Ada")),
        List.of(), 20, aggregation);
  }

  private void giveQueryOnlyPermissions(User user) {
    String role = "REPORT_" + UUID.randomUUID();
    jdbc.update("INSERT INTO tenant_members(tenant_id,user_id,role,enabled) VALUES(1,?,'OPERATOR',TRUE)", user.getId());
    jdbc.update("INSERT INTO roles(role_key,identity_key,tenant_id,display_name,built_in,enabled) VALUES(?,?,1,?,FALSE,TRUE)",
        role, "tenant:1:" + role, role);
    long roleId = jdbc.queryForObject("SELECT id FROM roles WHERE tenant_id=1 AND role_key=?", Long.class, role);
    jdbc.update("INSERT INTO role_permissions(role_id,permission_id) SELECT ?,id FROM permissions WHERE permission_key IN ('query:read','query:manage')",
        roleId);
    jdbc.update("""
        INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id,enabled)
        SELECT m.id,?,s.id,TRUE FROM tenant_members m CROSS JOIN resource_scopes s
        WHERE m.tenant_id=1 AND m.user_id=? AND s.tenant_id=1 AND s.scope_type='TENANT' AND s.scope_key='*'
        """, roleId, user.getId());
  }

  private GameEnvironment environment(String name) {
    var environment = new GameEnvironment();
    environment.setTenantId(1L);
    environment.setGameId(game);
    environment.setEnvironmentKey(name);
    environment.setName(name);
    return environments.saveAndFlush(environment);
  }

  private Zone zoneIn(GameEnvironment environment) {
    var zone = new Zone();
    zone.setTenantId(1L);
    zone.setGameId(game);
    zone.setEnvironmentId(environment.getId());
    zone.setName("report-" + UUID.randomUUID());
    return zones.saveAndFlush(zone);
  }

  @Test void boundPageQueryUsesPublishedKeysViewerAccessAndSelectedOutput() throws Exception {
    var filtered = new PreviewRequest(definition.context(), List.of("name", "balance"),
        List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
    long id = save(Visibility.PROJECT, null, owner, filtered).path("id").asLong();
    String route = "/custom/bound-query-" + id;
    var source = Map.of("type", "query", "id", id, "version", 0,
        "queryFilters", Map.of("name", Map.of("source", "input")));
    var component = Map.of("id", "rows", "type", "table", "dataSource", source,
        "columns", List.of(Map.of("key", "name", "label", "Player")));
    String pages = "/api/admin/config/page-definitions";
    var unsafe = new HashMap<>(component);
    unsafe.put("exportable", true);
    call(post(pages), Map.of("pageKey", "bound-query-" + id, "moduleKey", "players", "name", "Players", "route", route,
        "configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(unsafe)))), admin, 400);
    var page = call(post(pages), Map.of("pageKey", "bound-query-" + id, "moduleKey", "players", "name", "Players",
        "route", route, "configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(component)))), admin, 200);
    String config = pages + "/" + page.path("id").asLong();
    long release = call(post(config + "/publish").param("version", page.path("version").asText()), null, admin, 202)
        .path("id").asLong();
    outbox.processOnce();
    assertThat(call(get(config + "/releases/" + release), null, admin, 200).path("status").asText()).isEqualTo("SUCCEEDED");
    long revision = call(get("/api/pages/by-route").param("route", route), null, reader, 200).path("revision").asLong();
    var submitted = Map.of("route", route, "revision", revision, "componentId", "rows", "values", Map.of("name", "Lin"));
    when(executor.readPinned(eq(dataset), argThat(request -> request.filters().get(0).value().equals("Lin")), any(), anyString()))
        .thenReturn(new ReadResult(List.of(), List.of(Map.of("name", "Lin", "balance", "123")), false, "COMPLETE", 1));
    var row = call(post("/api/pages/query"), submitted, reader, 200).path("rows").get(0);
    assertThat(row.path("name").asText()).isEqualTo("Lin");
    assertThat(row.has("balance")).isFalse();
    call(post("/api/pages/query"), submitted, outsider, 403);
    call(post("/api/pages/query"), Map.of("route", route, "revision", revision, "componentId", "rows",
        "values", Map.of("balance", "123")), reader, 400);
    call(post("/api/pages/query"), Map.of("route", route, "revision", revision + 1, "componentId", "rows",
        "values", Map.of("name", "Lin")), reader, 409);
    assertThat(call(get(path(id)), null, owner, 200).path("definition").path("filters").get(0).path("value").asText())
        .isEqualTo("Ada");
  }

  @Test void templateInputTargetsOnlyFixedParametersInItsVersion() throws Exception {
    var filtered = new PreviewRequest(definition.context(), definition.fields(),
        List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
    long id = save(Visibility.PROJECT, null, owner, filtered).path("id").asLong();
    var source = Map.of("type", "query", "id", id, "version", 0,
        "queryFilters", Map.of("name", Map.of("source", "static", "value", "Ada")));
    var component = Map.of("id", "rows", "type", "table", "dataSource", source,
        "columns", List.of(Map.of("key", "name", "label", "Player")));
    var input = Map.of("componentId", "rows", "field", "name", "label", "Player name");
    String config = json.writeValueAsString(Map.of("version", 1, "components", List.of(component), "assetInputs", List.of(input)));
    var request = new HashMap<>(Map.of("kind", "COMPONENT", "name", "Player card", "tags", "", "configJson", config));
    var asset = call(post("/api/admin/page-assets"), request, admin, 200);
    assertThat(call(get("/api/admin/page-assets/" + asset.path("id").asLong() + "/revisions/1"), null, admin, 200)
        .path("configJson").asText()).isEqualTo(config);
    request.put("configJson", config.replace("\"componentId\":\"rows\"", "\"componentId\":\"missing\""));
    call(post("/api/admin/page-assets"), request, admin, 400);
    request.put("configJson", config.replace("\"source\":\"static\"", "\"source\":\"input\""));
    call(post("/api/admin/page-assets"), request, admin, 400);
  }

  @Test void outputBindingsRejectCyclesAndUnselectedColumns() throws Exception {
    var filtered = new PreviewRequest(definition.context(), definition.fields(),
        List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
    long id = save(Visibility.PROJECT, null, owner, filtered).path("id").asLong();
    var components = List.of(outputQuery(id, "from", "to", "name"), outputQuery(id, "to", "from", "name"));
    var body = new HashMap<>(Map.of("pageKey", "cycle", "moduleKey", "players", "name", "Cycle", "route", "/cycle",
        "configJson", json.writeValueAsString(Map.of("version", 1, "components", components))));
    call(post("/api/admin/config/page-definitions"), body, admin, 400);
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(outputQuery(id, "from", null, "balance")))));
    call(post("/api/admin/config/page-definitions"), body, admin, 400);
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components",
        List.of(outputQuery(id, "from", null, "name"), outputQuery(id, "to", "from", "name")))));
    call(post("/api/admin/config/page-definitions"), body, admin, 200);
  }

  @Test void multipleRowOutputsRequireAnArrayInputOnACommand() throws Exception {
    var filtered = new PreviewRequest(definition.context(), definition.fields(),
        List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
    long id = save(Visibility.PROJECT, null, owner, filtered).path("id").asLong();
    var table = new HashMap<>(outputQuery(id, "rows", null, "name"));
    table.put("outputSelection", "multiple");
    var command = new CommandDefinition();
    command.setTenantId(1L);
    command.setCommandKey("batch-" + UUID.randomUUID());
    command.setName("Batch command");
    command.setStatus("PUBLISHED");
    command.setInputSchemaJson("""
        {"type":"object","properties":{"players":{"type":"array","items":{"type":"string"}},"single":{"type":"string"}}}
        """);
    command = commandDefinitions.saveAndFlush(command);
    var binding = Map.of("source", "output", "componentId", "rows", "key", "name");
    var commandSource = new HashMap<String, Object>(Map.of("type", "command", "commandKey", command.getCommandKey(),
        "version", command.getVersion(), "params", Map.of("single", binding)));
    var form = Map.of("id", "batch", "type", "form", "dataSource", commandSource,
        "fields", List.of(Map.of("key", "reason", "type", "text")));
    var body = new HashMap<>(Map.of("pageKey", "multiple-output-" + id, "moduleKey", "players", "name", "Batch",
        "route", "/multiple-output-" + id));
    String pages = "/api/admin/config/page-definitions";

    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(table, form))));
    call(post(pages), body, admin, 400);
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components",
        List.of(table, outputQuery(id, "detail", "rows", "name")))));
    call(post(pages), body, admin, 400);
    commandSource.put("params", Map.of("players", binding));
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(table, form))));
    call(post(pages), body, admin, 200);
  }

  private Map<String, Object> outputQuery(long id, String component, String dependency, String output) {
    var source = new HashMap<String, Object>(Map.of("type", "query", "id", id, "version", 0));
    if (dependency != null) source.put("queryFilters", Map.of("name", Map.of("source", "output", "componentId", dependency, "key", "name")));
    return Map.of("id", component, "type", "table", "dataSource", source, "outputColumns", List.of(output),
        "columns", List.of(Map.of("key", "name", "label", "Player")));
  }

  @Test void pageChartRequiresARealGroupAndMetric() throws Exception {
    long id = save(Visibility.PROJECT, null, owner, aggregatedDefinition).path("id").asLong();
    var component = new HashMap<String, Object>(Map.of("id", "chart", "type", "chart", "dataSource",
        Map.of("type", "query", "id", id, "version", 0), "columns",
        List.of(Map.of("key", "name", "label", "Player"), Map.of("key", "__gm_metric_1", "label", "Total"))));
    var body = new HashMap<>(Map.of("pageKey", "chart", "moduleKey", "players", "name", "Chart", "route", "/chart"));
    component.put("chart", Map.of("mode", "bar", "group", "__gm_metric_1", "metric", "name"));
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(component))));
    call(post("/api/admin/config/page-definitions"), body, admin, 400);
    component.put("chart", Map.of("mode", "bar", "group", "name", "metric", "__gm_metric_1"));
    body.put("configJson", json.writeValueAsString(Map.of("version", 1, "components", List.of(component))));
    call(post("/api/admin/config/page-definitions"), body, admin, 200);
  }

  @Test void teamSharingRequiresActiveMembershipAndMatchingGame() throws Exception {
    Team team = team(game); TeamMember membership = member(team, reader);
    long id = save(Visibility.TEAM, team.getId(), admin).path("id").asLong();
    call(get(path(id)), null, reader, 200); call(get(path(id)), null, owner, 403);
    membership.setEnabled(false); members.saveAndFlush(membership);
    call(get(path(id)), null, reader, 403);
    membership.setEnabled(true); members.saveAndFlush(membership);
    team.setEnabled(false); teams.saveAndFlush(team);
    call(get(path(id)), null, reader, 403);
    call(post("/api/data-platform/questions"), form("Disabled", Visibility.TEAM, team.getId(), 0), admin, 400);
    Team foreign = team(otherGame());
    call(post("/api/data-platform/questions"), form("Wrong game", Visibility.TEAM, foreign.getId(), 0), admin, 400);
    Team restricted = team(game);
    call(post("/api/data-platform/questions"), form("Not member", Visibility.TEAM, restricted.getId(), 0), owner, 403);
  }

  @Test void fieldPoliciesAndDisabledUsersHideSharedDefinitions() throws Exception {
    long id = save(Visibility.PROJECT, null, owner).path("id").asLong();
    FieldPolicy policy = new FieldPolicy(); policy.setTenantId(1L); policy.setResourceKind("dataset:" + dataset);
    policy.setFieldName("name"); policy.setViewPermission("users:manage"); policy = policies.saveAndFlush(policy);
    call(get(path(id)), null, reader, 403);
    assertThat(call(get("/api/data-platform/questions").param("gameId", "" + game), null, reader, 200).path("items")).isEmpty();
    policies.delete(policy);
    User user = user(reader); user.setEnabled(false); users.saveAndFlush(user);
    var response = perform(get(path(id)), null, reader);
    assertThat(response.getStatus()).isIn(401, 403);
  }

  @Test void favoritesAreIdempotentIsolatedAndCascadedWithoutChangingVersion() throws Exception {
    long id = save(Visibility.PROJECT, null, owner).path("id").asLong();
    for (int i = 0; i < 2; i++) call(put(path(id) + "/favorite"), Map.of("favorite", true), reader, 200);
    JsonNode saved = call(get(path(id)), null, reader, 200);
    assertThat(saved.path("favorite").asBoolean()).isTrue(); assertThat(saved.path("version").asLong()).isZero();
    assertThat(call(get(path(id)), null, owner, 200).path("favorite").asBoolean()).isFalse();
    call(put(path(id) + "/favorite"), Map.of("favorite", true), outsider, 403);
    assertThat(favorites.findByTenantIdAndQuestionIdAndUserId(1, id, user(reader).getId())).isPresent();
    call(delete(path(id)).param("version", "0"), null, owner, 200);
    assertThat(favorites.findByTenantIdAndQuestionIdAndUserId(1, id, user(reader).getId())).isEmpty();
  }

  @Test void visualizationsArePersonalOrSharedAndNeverTouchQuestionVersion() throws Exception {
    long id = save(Visibility.PROJECT, null, owner, aggregatedDefinition).path("id").asLong();
    // Personal save persists per user and is returned to the same user only.
    JsonNode saved = call(put(path(id) + "/visualization"), Map.of("view", "bar", "group", "name", "metric", "__gm_metric_0"), reader, 200);
    assertThat(saved.path("visualization").path("view").asText()).isEqualTo("bar");
    assertThat(saved.path("version").asLong()).isZero();
    JsonNode readerView = call(get(path(id)), null, reader, 200);
    assertThat(readerView.path("visualization").path("metric").asText()).isEqualTo("__gm_metric_0");
    assertThat(readerView.path("sharedVisualization").isNull()).isTrue();
    assertThat(call(get(path(id)), null, owner, 200).path("visualization").isNull()).isTrue();
    // Contributing a shared default is visible to everyone with their personal view kept intact.
    JsonNode shared = call(put(path(id) + "/visualization/shared"), Map.of("view", "line", "group", "name", "metric", "__gm_metric_1"), owner, 200);
    assertThat(shared.path("sharedVisualization").path("contributor").asText()).startsWith("owner-");
    JsonNode afterShare = call(get(path(id)), null, reader, 200);
    assertThat(afterShare.path("visualization").path("view").asText()).isEqualTo("bar");
    assertThat(afterShare.path("sharedVisualization").path("config").path("view").asText()).isEqualTo("line");
    assertThat(afterShare.path("version").asLong()).isZero();
    // A visualization save must not invalidate the question version for a later definition save.
    call(put(path(id)), form("Still valid", Visibility.PROJECT, null, 0, aggregatedDefinition), owner, 200);
    // Validation and authorization boundaries.
    call(put(path(id) + "/visualization"), Map.of("view", "pie"), reader, 400);
    call(put(path(id) + "/visualization"), Map.of("view", "table", "group", "x".repeat(101)), reader, 400);
    call(put(path(id) + "/visualization"), Map.of("view", "table"), outsider, 403);
    call(put(path(id) + "/visualization/shared"), Map.of("view", "table"), outsider, 403);
    call(put(path(id) + "/visualization").header("X-Game", "" + otherGame()), Map.of("view", "table"), owner, 400);
    // Re-sharing overwrites the single shared row (last write wins).
    call(put(path(id) + "/visualization/shared"), Map.of("view", "table"), reader, 200);
    assertThat(call(get(path(id)), null, owner, 200).path("sharedVisualization").path("config").path("view").asText()).isEqualTo("table");
    // Deleting the question cascades both personal and shared rows.
    call(delete(path(id)).param("version", "1"), null, owner, 200);
    assertThat(visualizations.findByTenantIdAndQuestionIdAndUserId(1, id, user(reader).getId())).isEmpty();
    assertThat(visualizations.findByTenantIdAndQuestionIdAndUserId(1, id, 0L)).isEmpty();
  }

  @Test void visualizationSettingsMustMatchTheAggregationDefinition() throws Exception {
    long plain = save(Visibility.PROJECT, null, owner).path("id").asLong();
    long aggregated = save(Visibility.PROJECT, null, owner, aggregatedDefinition).path("id").asLong();
    // A question without an aggregation keeps a plain table view only.
    call(put(path(plain) + "/visualization"), Map.of("view", "table"), reader, 200);
    call(put(path(plain) + "/visualization"), Map.of("view", "bar"), reader, 400);
    call(put(path(plain) + "/visualization"), Map.of("view", "line"), reader, 400);
    call(put(path(plain) + "/visualization"), Map.of("view", "table", "group", "name"), reader, 400);
    call(put(path(plain) + "/visualization"), Map.of("view", "table", "metric", "__gm_metric_0"), reader, 400);
    call(put(path(plain) + "/visualization/shared"), Map.of("view", "line"), owner, 400);
    assertThat(visualizations.findByTenantIdAndQuestionIdAndUserId(1, plain, 0L)).isEmpty();
    // Aggregated questions accept views built from the declared groups and metric aliases.
    call(put(path(aggregated) + "/visualization"), Map.of("view", "table", "group", "name", "metric", "__gm_metric_0"), reader, 200);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "bar", "group", "name", "metric", "__gm_metric_1"), reader, 200);
    call(put(path(aggregated) + "/visualization/shared"), Map.of("view", "line", "group", "name", "metric", "__gm_metric_0"), owner, 200);
    assertThat(call(get(path(aggregated)), null, reader, 200).path("visualization").path("metric").asText()).isEqualTo("__gm_metric_1");
    assertThat(call(get(path(aggregated)), null, owner, 200).path("sharedVisualization").path("config").path("view").asText()).isEqualTo("line");
    // Unknown group, non-alias metric, out-of-range index and a chart without axes are refused.
    call(put(path(aggregated) + "/visualization"), Map.of("view", "bar", "group", "balance", "metric", "__gm_metric_0"), reader, 400);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "bar", "group", "name", "metric", "name"), reader, 400);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "bar", "group", "name", "metric", "__gm_metric_2"), reader, 400);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "table", "group", "name", "metric", "__gm_metric_9"), reader, 400);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "bar", "group", "name"), reader, 400);
    // Unknown JSON properties are rejected at the HTTP boundary and never reach the service.
    call(put(path(aggregated) + "/visualization"), Map.of("view", "table", "unexpected", "x"), reader, 400);
    // Rejected writes never altered the persisted personal preference or the question version.
    assertThat(visualizations.findByTenantIdAndQuestionIdAndUserId(1, aggregated, user(reader).getId()).orElseThrow().getMetricField()).isEqualTo("__gm_metric_1");
    assertThat(visualizations.findByTenantIdAndQuestionIdAndUserId(1, aggregated, user(reader).getId()).orElseThrow().getView()).isEqualTo("bar");
    // Game and tenant isolation of the visualization endpoints is unchanged.
    call(put(path(aggregated) + "/visualization").header("X-Game", "" + otherGame()), Map.of("view", "table"), owner, 400);
    var otherTenant = new Tenant(); otherTenant.setTenantKey(UUID.randomUUID().toString()); otherTenant.setName("Other");
    call(put(path(aggregated) + "/visualization").header("X-Tenant", "" + tenants.save(otherTenant).getId()), Map.of("view", "table"), owner, 403);
    call(put(path(aggregated) + "/visualization"), Map.of("view", "table"), outsider, 403);
  }

  @Test void enforcesTenantGameAndDatasetDeletionBoundaries() throws Exception {
    long id = save(Visibility.PRIVATE, null, owner).path("id").asLong();
    long otherGame = otherGame();
    call(get(path(id)).header("X-Game", "" + otherGame), null, owner, 400);
    call(delete(path(id)).header("X-Game", "" + otherGame).param("version", "0"), null, owner, 400);
    call(put(path(id) + "/favorite").header("X-Game", "" + otherGame), Map.of("favorite", true), owner, 400);
    var tenant = new Tenant(); tenant.setTenantKey(UUID.randomUUID().toString()); tenant.setName("Other");
    long tenantId = tenants.save(tenant).getId();
    call(get(path(id)).header("X-Tenant", "" + tenantId), null, owner, 403);
    call(delete("/api/data-platform/datasets/" + dataset).param("version", "0"), null, admin, 400);
    assertThat(questions.findByTenantIdAndId(1, id)).isPresent();
  }

  @Test void definitionAndSharingChangesDuringReadInvalidateResponse() throws Exception {
    long id = save(Visibility.PROJECT, null, owner).path("id").asLong();
    when(executor.readPinned(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      var stored = questions.findById(id).orElseThrow(); stored.setName("Changed during read"); questions.saveAndFlush(stored);
      return new ReadResult(List.of(), List.of(Map.of("name", "must not escape")), false, "COMPLETE", 1);
    });
    call(post(path(id) + "/run"), Map.of("version", 0), reader, 409);
    when(executor.readPinned(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      var stored = questions.findById(id).orElseThrow(); stored.setVisibility("PRIVATE"); questions.saveAndFlush(stored);
      return new ReadResult(List.of(), List.of(), false, "COMPLETE", 1);
    });
    call(post(path(id) + "/run"), Map.of("version", 1), reader, 403);
  }

  @Test void rejectsInvalidFormsAtHttpBoundary() throws Exception {
    call(post("/api/data-platform/questions"), form(" ", Visibility.PRIVATE, null, 0), owner, 400);
    call(post("/api/data-platform/questions"), form("Invalid", Visibility.PRIVATE, 123L, 0), owner, 400);
    call(post("/api/data-platform/questions"), form("Invalid", Visibility.TEAM, null, 0), owner, 400);
    call(get("/api/data-platform/questions").param("gameId", "" + game).param("page", "-1"), null, owner, 400);
  }

  private String path(long id) { return "/api/data-platform/questions/" + id; }
  private Form form(String name, Visibility visibility, Long team, long version) {
    return new Form(name, "Description", dataset, definition, visibility, team, version);
  }
  private Form form(String name, Visibility visibility, Long team, long version, PreviewRequest request) {
    return new Form(name, "Description", dataset, request, visibility, team, version);
  }
  private JsonNode save(Visibility visibility, Long team, String token) throws Exception {
    return call(post("/api/data-platform/questions"), form("Saved", visibility, team, 0), token, 200);
  }
  private JsonNode save(Visibility visibility, Long team, String token, PreviewRequest request) throws Exception {
    return call(post("/api/data-platform/questions"), form("Saved", visibility, team, 0, request), token, 200);
  }
  private long grant(String username) throws Exception {
    return call(post("/api/data-platform/grants"), new GrantForm(dataset, "USER", username, any), admin, 200).path("id").asLong();
  }
  private long otherGame() {
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(UUID.randomUUID().toString()); project.setName("Other");
    return games.save(project).getId();
  }
  private Team team(long gameId) {
    Team team = new Team(); team.setTenantId(1L); team.setGameId(gameId); team.setName("Operations"); team.setTeamKey(UUID.randomUUID().toString());
    return teams.save(team);
  }
  private TeamMember member(Team team, String token) {
    TeamMember member = new TeamMember(); member.setTenantId(1L); member.setTeamId(team.getId()); member.setUserId(user(token).getId());
    return members.save(member);
  }
  private final Map<String, Long> identities = new HashMap<>();
  private User user(String token) { return users.findById(identities.get(token)).orElseThrow(); }
  private String login(String name, String role) throws Exception {
    User user = new User(); user.setUsername(name); user.setPassword(encoder.encode("question-test-password")); user.setRole(role); user.setTenantId(1L);
    user = users.save(user);
    String token = call(post("/api/auth/login"), Map.of("username", name, "password", "question-test-password"), null, 200).path("token").asText();
    identities.put(token, user.getId()); return token;
  }
  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }
  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsByteArray()).path("data");
  }
}
