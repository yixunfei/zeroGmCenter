package com.gmweb.questions;

import com.fasterxml.jackson.databind.*;
import java.nio.file.Files;
import java.nio.file.Path;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.routing.DatasetQueryService.PinnedRead;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.service.FieldPolicyService.Decision;
import com.gmweb.questions.DashboardContract.*;
import com.gmweb.questions.QuestionContract.Visibility;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Dashboard persistence, per-card authorization, parameter mapping, drift handling and delete
 * reference protection; external planning/execution are isolated so every status is asserted directly.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:dashboards;MODE=MySQL;DB_CLOSE_DELAY=-1", "app.auth.rate-limit=1000",
    "app.dashboard.refresh-concurrency=2", "app.dashboard.max-inflight-refreshes=1",
    "app.dashboard.card-timeout-seconds=1", "app.dashboard.refresh-timeout-seconds=10"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DashboardApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired TenantRepository tenants;
  @Autowired TeamRepository teams;
  @Autowired TeamMemberRepository members;
  @Autowired DatasetQuestionRepository questions;
  @Autowired DashboardRepository boards;
  @Autowired DashboardCardRepository cards;
  @Autowired DatasetFieldAccess fieldAccess;
  @Autowired JdbcTemplate jdbc;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetQueryService executor;
  @SpyBean QuestionCardRunner runner;
  @SpyBean QuestionAccess questionAccess;
  @Value("${app.dashboard.card-timeout-seconds}") int cardTimeoutSeconds;
  private String admin, owner, reader;
  private long game, dataset;
  private long aggregatedQuestion;
  /** Declares a filter on `name` so cards may override its value through the parameter mapping. */
  private final PreviewRequest aggregatedDefinition = new PreviewRequest(new Context(null, "eu", null, null),
      List.of("name", "balance"), List.of(new Filter("name", Operator.EQ, "Bob")), List.of(), 20,
      new Aggregation(List.of("name"),
          List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null),
              new Aggregation.Metric(Aggregation.Operation.SUM, "balance"))));
  private final ScopePolicy any = new ScopePolicy(Map.of());

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_EQ_DASHBOARD_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
    properties.add("app.dashboard.card-timeout-seconds", () -> 3);
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("admin-" + suffix, "ADMIN"); owner = login("owner-" + suffix, "OPERATOR");
    reader = login("reader-" + suffix, "OPERATOR");
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(suffix); project.setName("Dashboards");
    game = games.save(project).getId();
    dataset = call(post("/api/data-platform/datasets"), new DatasetForm(game, "players", "Players",
        List.of(new Field("name", ValueType.STRING, false), new Field("balance", ValueType.DECIMAL, false)), 0), admin, 200).path("id").asLong();
    grant("owner-" + suffix); grant("reader-" + suffix);
    stubPlanner(dataset, "Players");
    // The pinned definition declares region "eu" and cards may override channelKey "web": both
    // dimensions must exist for the game or requireReadable rejects the board save outright.
    call(post("/api/data-platform/dimensions"), Map.of("gameId", game, "kind", "REGION", "key", "eu", "name", "Europe"), admin, 200);
    call(post("/api/data-platform/dimensions"), Map.of("gameId", game, "kind", "CHANNEL", "key", "web", "name", "Web"), admin, 200);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      return new PinnedRead(sample("Ada"), request.aggregation() == null
          ? fieldAccess.viewDecisions(dataset, request.fields()) : Map.of());
    });
    aggregatedQuestion = saveQuestion("Aggregated", owner);
  }

  /** Stubs planning for one dataset; an unstubbed dataset id NPEs inside QuestionService.save. */
  private void stubPlanner(long datasetId, String name) {
    when(planner.prepare(eq(datasetId), any())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      return new DatasetQueryPlanner.Prepared(null, null, null, new PreviewPlan(datasetId, name, "MYSQL", "Default",
          request.context(), request.limit(), 1_000_000, 10, 0, "PREVIEW_ONLY",
          new ExecutionStamp(datasetId, 1, 1, 1, Map.of("dataset", 0L)), List.of()));
    });
  }

  @Test void boardsPersistCardsAreVersionedAndIsolatedByGameAndTenant() throws Exception {
    JsonNode created = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PRIVATE,
        List.of(card("Headline", aggregatedQuestion, "__gm_metric_1"))), owner, 200);
    long id = created.path("id").asLong();
    assertThat(created.path("editable").asBoolean()).isTrue();
    assertThat(created.path("cards").get(0).path("questionName").asText()).isEqualTo("Aggregated");
    assertThat(created.path("cards").get(0).path("questionVersion").asLong()).isZero();
    // Card params round-trip for editable viewers so the editor can prefill them.
    assertThat(created.path("cards").get(0).path("params").isNull()).isTrue();
    // A private board is invisible to other tenants' users and to non-owners.
    call(get(path(id)), null, reader, 403);
    var otherTenant = new Tenant(); otherTenant.setTenantKey(UUID.randomUUID().toString()); otherTenant.setName("Other");
    call(get(path(id)).header("X-Tenant", "" + tenants.save(otherTenant).getId()), null, owner, 403);
    // Publishing as project-wide makes the board readable, including its per-card state.
    call(put(path(id)).param("version", "0"), board("Board", Visibility.PROJECT,
        List.of(card("Headline", aggregatedQuestion, "__gm_metric_1"))), owner, 200);
    JsonNode detail = call(get(path(id)), null, reader, 200);
    assertThat(detail.path("cards").get(0).path("state").asText()).isEqualTo("READABLE");
    // A board save with a stale version is refused rather than silently merged.
    call(put(path(id)).param("version", "0"), board("Stale", Visibility.PROJECT, List.of()), owner, 409);
    // Cross-game boundaries stay closed.
    call(get(path(id)).header("X-Game", "" + otherGame()), null, owner, 400);
    call(post("/api/data-platform/dashboards").header("X-Game", "" + otherGame()),
        board("Wrong game", Visibility.PRIVATE, List.of()), owner, 400);
    assertThat(call(get("/api/data-platform/dashboards").param("gameId", "" + game), null, owner, 200).path("items").size()).isEqualTo(1);
  }

  @Test void boardCardReplaceIsAtomicAndPositionReassigned() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("A", aggregatedQuestion, "__gm_metric_0"), card("B", aggregatedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    JsonNode replaced = call(put(path(id)).param("version", "0"), board("Board", Visibility.PROJECT,
        List.of(card("Only", aggregatedQuestion, "__gm_metric_1"))), owner, 200);
    assertThat(replaced.path("version").asLong()).isEqualTo(1L);
    assertThat(replaced.path("cards").size()).isEqualTo(1);
    assertThat(replaced.path("cards").get(0).path("title").asText()).isEqualTo("Only");
    assertThat(replaced.path("cards").get(0).path("position").asInt()).isZero();
    assertThat(cards.findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(1, id)).hasSize(1);
    call(delete(path(id)).param("version", "1"), null, owner, 200);
    assertThat(cards.findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(1, id)).isEmpty();
    assertThat(boards.findByTenantIdAndId(1, id)).isEmpty();
  }

  @Test void unknownFieldsCrossGameCardsAndCardLimitsAreRefused() throws Exception {
    Map<String, Object> unknown = json.convertValue(board("Unknown keys", Visibility.PROJECT, List.of()),
        json.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
    unknown.put("unexpected", "x");
    call(post("/api/data-platform/dashboards"), unknown, owner, 400);
    long foreign = otherGameQuestion();
    call(post("/api/data-platform/dashboards"), board("Foreign question", Visibility.PROJECT,
        List.of(new CardForm("Cross game", foreign, null, view("table", null, null)))), owner, 400);
    List<CardForm> many = new ArrayList<>();
    for (int i = 0; i < 13; i++) many.add(card("Card " + i, aggregatedQuestion, "__gm_metric_0"));
    call(post("/api/data-platform/dashboards"), board("Too many", Visibility.PROJECT, many), owner, 400);
  }

  @Test void refreshMergesParamsRunsPerCardAndIsolatesFailures() throws Exception {
    CardParams params = new CardParams(Map.of("name", "Ada"), Map.of("channelKey", "web"));
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(new CardForm("Filtered", aggregatedQuestion, params, view("bar", "name", "__gm_metric_1")),
            card("Plain", aggregatedQuestion, "__gm_metric_0"))), owner, 200).path("id").asLong();
    assertThat(call(get(path(id)), null, owner, 200).path("cards").get(0).path("params").path("filters").path("name").asText())
        .isEqualTo("Ada");
    ArgumentCaptor<PreviewRequest> captured = ArgumentCaptor.forClass(PreviewRequest.class);
    JsonNode refreshed = call(post(path(id) + "/refresh"), null, reader, 200);
    verify(executor, atLeastOnce()).readPinnedForDelivery(eq(dataset), captured.capture(), any(), anyString());
    // Cards run concurrently: assert on the filtered card's merged request, not on capture order.
    assertThat(captured.getAllValues()).anySatisfy(request -> {
      assertThat(request.filters()).hasSize(1);
      assertThat(request.filters().get(0).field()).isEqualTo("name");
      assertThat(request.filters().get(0).value()).isEqualTo("Ada");
      assertThat(request.context().channelKey()).isEqualTo("web");
    });
    assertThat(refreshed.path("gameId").asLong()).isEqualTo(game);
    assertThat(refreshed.path("version").asLong(-1)).isEqualTo(0L);
    assertThat(refreshed.path("cards").size()).isEqualTo(2);
    assertThat(refreshed.path("cards").get(0).path("status").asText()).isEqualTo("OK");
    // A failing card never clears its neighbour's result; the stub discriminates by merged request.
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      if ("Ada".equals(request.filters().get(0).value())) throw new IllegalArgumentException("source unavailable");
      return new PinnedRead(sample("Grace"), Map.of());
    });
    JsonNode mixed = call(post(path(id) + "/refresh"), null, reader, 200);
    assertThat(mixed.path("cards").get(0).path("status").asText()).isEqualTo("FAILED");
    assertThat(mixed.path("cards").get(0).path("reason").asText()).isEqualTo("source unavailable");
    assertThat(mixed.path("cards").get(1).path("status").asText()).isEqualTo("OK");
  }

  @Test void unreadableCardsAreWithheldAndDriftedCardsRefuseToRun() throws Exception {
    long privateQuestion = saveQuestion("Private", owner, QuestionContract.Visibility.PRIVATE);
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(new CardForm("Private card", privateQuestion, null, view("table", null, null)),
            card("Aggregated card", aggregatedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    JsonNode asReader = call(get(path(id)), null, reader, 200);
    assertThat(asReader.path("cards").get(0).path("state").asText()).isEqualTo("FORBIDDEN");
    // Withheld card fields are explicit JSON nulls in the response, not absent keys.
    assertThat(asReader.path("cards").get(0).path("title").isNull()).isTrue();
    assertThat(asReader.path("cards").get(0).path("questionName").isNull()).isTrue();
    JsonNode refreshed = call(post(path(id) + "/refresh"), null, reader, 200);
    assertThat(refreshed.path("cards").get(0).path("status").asText()).isEqualTo("FORBIDDEN");
    assertThat(refreshed.path("cards").get(0).path("reason").isNull()).isTrue();
    assertThat(refreshed.path("cards").get(1).path("status").asText()).isEqualTo("OK");
    // The pinned query moves on: the card must refuse to run with the stale pinned version.
    call(put("/api/data-platform/questions/" + aggregatedQuestion), questionForm("Aggregated v2", 0), owner, 200);
    JsonNode drifted = call(post(path(id) + "/refresh"), null, reader, 200);
    assertThat(drifted.path("cards").get(1).path("status").asText()).isEqualTo("DRIFTED");
    assertThat(drifted.path("cards").get(1).path("latestVersion").asLong()).isEqualTo(1L);
    assertThat(drifted.path("cards").get(1).path("result").isNull()).isTrue();
    // The unreadable card is unaffected by the drift of its neighbour.
    assertThat(drifted.path("cards").get(0).path("status").asText()).isEqualTo("FORBIDDEN");
  }

  /** Revoking the pinned question's share withholds the card even from the board's editor. */
  @Test void editorsLoseCardMetadataWhenQuestionAccessIsRevokedAndRegainItWhenRestored() throws Exception {
    String creator = login("creator-" + UUID.randomUUID(), "OPERATOR");
    long sharedQuestion = call(post("/api/data-platform/questions"), questionForm("Shared", 0), creator, 200).path("id").asLong();
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("Headline", sharedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    // The question's owner turns it private: the editor keeps the board but loses the card.
    call(put("/api/data-platform/questions/" + sharedQuestion), questionForm("Shared v2", 0, Visibility.PRIVATE), creator, 200);
    JsonNode asEditor = call(get(path(id)), null, owner, 200);
    assertThat(asEditor.path("editable").asBoolean()).isTrue();
    JsonNode withheld = asEditor.path("cards").get(0);
    assertThat(withheld.path("state").asText()).isEqualTo("FORBIDDEN");
    assertThat(withheld.path("title").isNull()).isTrue();
    assertThat(withheld.path("questionId").isNull()).isTrue();
    assertThat(withheld.path("questionVersion").isNull()).isTrue();
    assertThat(withheld.path("questionName").isNull()).isTrue();
    assertThat(withheld.path("visualization").isNull()).isTrue();
    assertThat(withheld.path("params").isNull()).isTrue();
    assertThat(withheld.path("latestVersion").isNull()).isTrue();
    // Saving a board that still holds the unreadable card is refused; the editor must remove it.
    call(put(path(id)).param("version", asEditor.path("version").asText()), board("Board", Visibility.PROJECT,
        List.of(card("Headline", sharedQuestion, "__gm_metric_1"))), owner, 403);
    // Restoring the share brings the full card back for the same editor.
    call(put("/api/data-platform/questions/" + sharedQuestion), questionForm("Shared v3", 1, Visibility.PROJECT), creator, 200);
    JsonNode restored = call(get(path(id)), null, owner, 200);
    assertThat(restored.path("cards").get(0).path("state").asText()).isEqualTo("READABLE");
    assertThat(restored.path("cards").get(0).path("questionName").asText()).isEqualTo("Shared v3");
    assertThat(restored.path("cards").get(0).path("title").asText()).isEqualTo("Headline");
  }

  /** A card row whose question is gone (pre-protection residue) discloses nothing about the query. */
  @Test void cardsOfDeletedQuestionsExposeNoQueryMetadata() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("Headline", aggregatedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    // Delete protection makes this unreachable through the API today; simulate legacy residue
    // directly to prove the view path stays safe regardless of how the state arose.
    questions.findByTenantIdAndId(1, aggregatedQuestion).ifPresent(questions::delete);
    JsonNode deleted = call(get(path(id)), null, owner, 200).path("cards").get(0);
    assertThat(deleted.path("state").asText()).isEqualTo("DELETED");
    assertThat(deleted.path("title").isNull()).isTrue();
    assertThat(deleted.path("questionId").isNull()).isTrue();
    assertThat(deleted.path("questionVersion").isNull()).isTrue();
    assertThat(deleted.path("questionName").isNull()).isTrue();
    assertThat(deleted.path("visualization").isNull()).isTrue();
    assertThat(deleted.path("params").isNull()).isTrue();
    JsonNode refreshed = call(post(path(id) + "/refresh"), null, owner, 200);
    assertThat(refreshed.path("cards").get(0).path("status").asText()).isEqualTo("DELETED");
  }

  /**
   * Directory authorization happens inside the repository query: the readable board is never lost
   * to pages full of invisible candidates, hasMore counts readable boards only, and search cannot
   * surface invisible names.
   */
  @Test void directoryAuthorizesInsideTheQuerySoInvisibleBoardsNeverLeak() throws Exception {
    for (int i = 0; i < 30; i++)
      call(post("/api/data-platform/dashboards"), board("Private " + i, Visibility.PRIVATE, List.of()), owner, 200);
    long visible = call(post("/api/data-platform/dashboards"), board("Visible", Visibility.PROJECT, List.of()), owner, 200)
        .path("id").asLong();
    Team team = new Team(); team.setTenantId(1L); team.setTeamKey("dash-" + UUID.randomUUID()); team.setName("Dash team");
    team.setGameId(game); team.setEnabled(true);
    long teamId = teams.save(team).getId();
    for (String token : List.of(owner, reader)) {
      TeamMember member = new TeamMember(); member.setTenantId(1L); member.setTeamId(teamId);
      member.setUserId(identities.get(token)); member.setEnabled(true);
      members.save(member);
    }
    call(post("/api/data-platform/dashboards"), new Form("Team board", "d", game, Visibility.TEAM, teamId, 0, List.of()), owner, 200);
    // Reader: only the PROJECT and TEAM boards are visible — on page 0, with hasMore false.
    JsonNode readerPage = call(get("/api/data-platform/dashboards").param("gameId", "" + game), null, reader, 200);
    assertThat(readerPage.path("items").size()).isEqualTo(2);
    Set<Long> readerIds = new HashSet<>();
    readerPage.path("items").forEach(item -> readerIds.add(item.path("id").asLong()));
    assertThat(readerIds).contains(visible);
    assertThat(readerPage.path("hasMore").asBoolean()).isFalse();
    assertThat(call(get("/api/data-platform/dashboards").param("gameId", "" + game).param("page", "1"), null, reader, 200)
        .path("items").size()).isZero();
    // Search cannot surface invisible boards, and hasMore never counts them.
    assertThat(call(get("/api/data-platform/dashboards").param("gameId", "" + game).param("search", "Private"), null, reader, 200)
        .path("items").size()).isZero();
    assertThat(call(get("/api/data-platform/dashboards").param("gameId", "" + game).param("search", "Visible"), null, reader, 200)
        .path("items").size()).isEqualTo(1);
    // The owner pages through all 32 boards in 30-item slices.
    JsonNode ownerPage0 = call(get("/api/data-platform/dashboards").param("gameId", "" + game), null, owner, 200);
    assertThat(ownerPage0.path("items").size()).isEqualTo(30);
    assertThat(ownerPage0.path("hasMore").asBoolean()).isTrue();
    assertThat(call(get("/api/data-platform/dashboards").param("gameId", "" + game).param("page", "1"), null, owner, 200)
        .path("items").size()).isEqualTo(2);
  }

  /** A slow card is abandoned at the card timeout; its neighbour still returns a full result. */
  @Test void refreshTimesOutSlowCardsWithoutTouchingNeighbours() throws Exception {
    CardParams params = new CardParams(Map.of("name", "Ada"), null);
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(new CardForm("Slow", aggregatedQuestion, params, view("table", null, null)),
            card("Fast", aggregatedQuestion, "__gm_metric_0"))), owner, 200).path("id").asLong();
    CountDownLatch release = new CountDownLatch(1);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      if ("Ada".equals(request.filters().get(0).value())) release.await(10, TimeUnit.SECONDS);
      return new PinnedRead(sample("Grace"), Map.of());
    });
    JsonNode refreshed = call(post(path(id) + "/refresh"), null, reader, 200);
    release.countDown();
    assertThat(refreshed.path("cards").get(0).path("status").asText()).isEqualTo("TIMEOUT");
    assertThat(refreshed.path("cards").get(0).path("reason").asText()).contains("结果未知");
    assertThat(refreshed.path("cards").get(0).path("result").isNull()).isTrue();
    assertThat(refreshed.path("cards").get(1).path("status").asText()).isEqualTo("OK");
    assertThat(refreshed.path("cards").get(1).path("result").isNull()).isFalse();
  }

  @Test void laterParallelCardCannotUseAnEarlierCardsWaitBudget() throws Exception {
    var first = new CardForm("First", aggregatedQuestion, new CardParams(Map.of("name", "first"), null), view("table", null, null));
    var second = card("Second", aggregatedQuestion, "__gm_metric_0");
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT, List.of(first, second)), owner, 200)
        .path("id").asLong();
    var bothRunning = new CountDownLatch(2);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      bothRunning.countDown();
      assertThat(bothRunning.await(5, TimeUnit.SECONDS)).isTrue();
      long runMillis = "first".equals(request.filters().get(0).value()) ? 10_000 : cardTimeoutSeconds * 1000L + 250;
      Thread.sleep(runMillis);
      return new PinnedRead(sample("late-value"), Map.of());
    });

    JsonNode results = call(post(path(id) + "/refresh"), null, reader, 200).path("cards");
    assertThat(bothRunning.getCount()).isZero();
    assertThat(results.get(0).path("status").asText()).isEqualTo("TIMEOUT");
    assertThat(results.get(1).path("status").asText()).isEqualTo("TIMEOUT");
    assertThat(results.get(1).path("result").isNull()).isTrue();
  }

  @Test void queuedCardGetsItsOwnBudgetWhenAWorkerIsAvailable() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT, List.of(
        card("Slow 1", aggregatedQuestion, "__gm_metric_0"), card("Slow 2", aggregatedQuestion, "__gm_metric_0"),
        new CardForm("Queued", aggregatedQuestion, new CardParams(Map.of("name", "queued"), null), view("table", null, null)))),
        owner, 200).path("id").asLong();
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      if (!"queued".equals(request.filters().get(0).value())) Thread.sleep(10_000);
      return new PinnedRead(sample("queued-value"), Map.of());
    });

    JsonNode results = call(post(path(id) + "/refresh"), null, reader, 200).path("cards");
    assertThat(results.get(0).path("status").asText()).isEqualTo("TIMEOUT");
    assertThat(results.get(1).path("status").asText()).isEqualTo("TIMEOUT");
    assertThat(results.get(2).path("status").asText()).isEqualTo("OK");
    assertThat(results.get(2).path("result").path("rows").get(0).path("name").asText()).isEqualTo("queued-value");
  }

  /** A second refresh while one is in flight is refused with an explicit busy signal. */
  @Test void concurrentRefreshesOfOneBoardAreRefusedAsBusy() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("Card", aggregatedQuestion, "__gm_metric_0"))), owner, 200).path("id").asLong();
    CountDownLatch started = new CountDownLatch(1), finish = new CountDownLatch(1);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      started.countDown();
      finish.await(10, TimeUnit.SECONDS);
      return new PinnedRead(sample("Grace"), Map.of());
    });
    AtomicReference<Exception> failure = new AtomicReference<>();
    Thread inflight = new Thread(() -> {
      try { call(post(path(id) + "/refresh"), null, reader, 200); }
      catch (Exception exception) { failure.set(exception); }
    });
    inflight.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).as("in-flight refresh should reach the executor").isTrue();
    var busyResponse = perform(post(path(id) + "/refresh"), null, reader);
    assertThat(busyResponse.getStatus()).isEqualTo(409);
    assertThat(utf8(busyResponse)).contains("已有一次刷新在进行中");
    finish.countDown();
    inflight.join(10000);
    assertThat(failure.get()).as("in-flight refresh should complete cleanly").isNull();
    // After the first refresh finished, the board accepts a new refresh immediately.
    assertThat(call(post(path(id) + "/refresh"), null, reader, 200).path("cards").get(0).path("status").asText()).isEqualTo("OK");
  }

  @Test void saturationRefusesAnotherBoardBeforeSubmittingItsCards() throws Exception {
    var cardForms = List.of(card("Card", aggregatedQuestion, "__gm_metric_0"));
    long first = call(post("/api/data-platform/dashboards"), board("Accepted", Visibility.PROJECT, cardForms), owner, 200)
        .path("id").asLong();
    long second = call(post("/api/data-platform/dashboards"), board("Waiting", Visibility.PROJECT, cardForms), owner, 200)
        .path("id").asLong();
    long hidden = call(post("/api/data-platform/dashboards"), board("Private", Visibility.PRIVATE, cardForms), owner, 200)
        .path("id").asLong();
    long empty = call(post("/api/data-platform/dashboards"), board("Empty", Visibility.PROJECT, List.of()), owner, 200)
        .path("id").asLong();
    var delivery = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(invocation -> {
      DashboardCard card = invocation.getArgument(0);
      if (card.getDashboardId() == first) {
        delivery.countDown();
        assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
      }
      return invocation.callRealMethod();
    }).when(runner).reviewDelivery(any(), any());

    var accepted = refreshWhile(first, delivery, release, () -> {
      var busy = perform(post(path(second) + "/refresh"), null, reader);
      assertThat(busy.getStatus()).isEqualTo(409);
      var body = json.readTree(utf8(busy));
      assertThat(body.path("error").path("code").asText()).isEqualTo("DASHBOARD_BUSY");
      assertThat(body.path("error").path("retryable").asBoolean()).isTrue();
      assertThat(body.hasNonNull("data")).isFalse();
      call(post(path(hidden) + "/refresh"), null, reader, 403);
      assertThat(call(post(path(empty) + "/refresh"), null, reader, 200).path("cards").isEmpty()).isTrue();
      verify(executor, times(1)).readPinnedForDelivery(eq(dataset), any(), any(), anyString());
      assertThat(refreshAudits(second)).isZero();
      return null;
    });
    assertThat(accepted.getStatus()).isEqualTo(200);
    assertThat(json.readTree(utf8(accepted)).path("data").path("cards").get(0).path("status").asText()).isEqualTo("OK");
    assertThat(call(post(path(second) + "/refresh"), null, reader, 200).path("cards").get(0).path("status").asText()).isEqualTo("OK");
    assertThat(refreshAudits(second)).isEqualTo(1);
  }

  private long refreshAudits(long board) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE tenant_id=1 AND action='DATASET_DASHBOARD_REFRESHED' AND target=?",
        Long.class, String.valueOf(board));
  }

  @Test void cardDrilldownUsesPinnedFiltersScopeAndReceipt() throws Exception {
    var params = new CardParams(Map.of("name", "Ada"), Map.of("channelKey", "web"));
    var created = call(post("/api/data-platform/dashboards"), board("Grouped", Visibility.PROJECT,
        List.of(new CardForm("Filtered", aggregatedQuestion, params, view("table", "name", "__gm_metric_0")))),
        owner, 200);
    long cardId = created.path("cards").get(0).path("id").asLong();
    String uri = path(created.path("id").asLong()) + "/cards/" + cardId + "/drilldown";
    var group = Map.<String, Object>of("name", "Ada");
    var token = "original-statistics-receipt";
    when(executor.drilldown(eq(dataset), any(), any(), eq(group), eq(token), anyString()))
        .thenReturn(sample("in-original-bucket"));

    var result = call(post(uri), new CardDetails(0L, group, token), reader, 200);
    assertThat(result.path("rows").get(0).path("name").asText()).isEqualTo("in-original-bucket");
    var request = ArgumentCaptor.forClass(PreviewRequest.class);
    verify(executor).drilldown(eq(dataset), request.capture(), eq(new ExecutionStamp(dataset, 1, 1, 1,
        Map.of("dataset", 0L))), eq(group), eq(token), anyString());
    assertThat(request.getValue().filters()).containsExactly(new Filter("name", Operator.EQ, "Ada"));
    assertThat(request.getValue().context().regionKey()).isEqualTo("eu");
    assertThat(request.getValue().context().channelKey()).isEqualTo("web");
    assertThat(request.getValue().aggregation()).isEqualTo(aggregatedDefinition.aggregation());
    assertThat(drilldownAudits(cardId)).isEqualTo(1);
  }

  @Test void cardDrilldownRejectsStaleBoardsAndUnsharedQueriesBeforeSourceDispatch() throws Exception {
    var created = call(post("/api/data-platform/dashboards"), board("Grouped", Visibility.PROJECT,
        List.of(card("Card", aggregatedQuestion, "__gm_metric_0"))), owner, 200);
    long id = created.path("id").asLong();
    long cardId = created.path("cards").get(0).path("id").asLong();
    String uri = path(id) + "/cards/" + cardId + "/drilldown";
    var group = Map.<String, Object>of("name", "Ada");

    var stale = perform(post(uri), new CardDetails(99L, group, null), reader);
    assertThat(stale.getStatus()).isEqualTo(409);
    assertThat(json.readTree(utf8(stale)).path("error").path("code").asText()).isEqualTo("DASHBOARD_CHANGED");
    call(put("/api/data-platform/questions/" + aggregatedQuestion),
        questionForm("Private query", 0, Visibility.PRIVATE), owner, 200);
    call(post(uri), new CardDetails(0L, group, null), reader, 403);
    verify(executor, never()).drilldown(anyLong(), any(), any(), any(), any(), anyString());
    assertThat(drilldownAudits(cardId)).isZero();
  }

  @Test void cardDrilldownWithholdsRowsWhenItsLookedUpBoardChangesDuringTheRead() throws Exception {
    var created = call(post("/api/data-platform/dashboards"), board("Grouped", Visibility.PROJECT,
        List.of(card("Card", aggregatedQuestion, "__gm_metric_0"))), owner, 200);
    long id = created.path("id").asLong();
    long cardId = created.path("cards").get(0).path("id").asLong();
    when(executor.drilldown(eq(dataset), any(), any(), any(), isNull(), anyString())).thenAnswer(invocation -> {
      jdbc.update("UPDATE dataset_dashboards SET version=version+1 WHERE tenant_id=1 AND id=?", id);
      return sample("obsolete-card-detail");
    });

    var result = perform(post(path(id) + "/cards/" + cardId + "/drilldown"),
        new CardDetails(0L, Map.of("name", "Ada"), null), reader);
    assertThat(result.getStatus()).isEqualTo(409);
    assertThat(utf8(result)).doesNotContain("obsolete-card-detail");
    assertThat(drilldownAudits(cardId)).isZero();
  }

  private long drilldownAudits(long card) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE tenant_id=1 AND action='DATASET_DASHBOARD_CARD_DETAIL_READ' AND target=?",
        Long.class, String.valueOf(card));
  }

  @Test void boardSharingRevokedDuringReadPreventsTheWholeRefreshResponse() throws Exception {
    var card = card("Headline", aggregatedQuestion, "__gm_metric_0");
    long id = call(post("/api/data-platform/dashboards"), board("Shared", Visibility.PROJECT, List.of(card)), owner, 200)
        .path("id").asLong();
    var sourceEntered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      sourceEntered.countDown();
      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
      return new PinnedRead(sample("held-board-result"), Map.of());
    });
    var response = refreshWhile(id, sourceEntered, release, () ->
        call(put(path(id)).param("version", "0"), new Form("Private", "Description", game, Visibility.PRIVATE, null, 0, null), owner, 200));
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(utf8(response)).doesNotContain("held-board-result", "questionVersion");
  }

  @Test void boardEditedDuringReadReturnsVersionConflictWithoutResults() throws Exception {
    var card = card("Headline", aggregatedQuestion, "__gm_metric_0");
    long id = call(post("/api/data-platform/dashboards"), board("Shared", Visibility.PROJECT, List.of(card)), owner, 200)
        .path("id").asLong();
    var sourceEntered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      sourceEntered.countDown();
      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
      return new PinnedRead(sample("obsolete-board-result"), Map.of());
    });
    var response = refreshWhile(id, sourceEntered, release, () ->
        call(put(path(id)), new Form("New title", "Description", game, Visibility.PROJECT, null, 0, null), owner, 200));
    assertThat(response.getStatus()).isEqualTo(409);
    assertThat(json.readTree(utf8(response)).path("error").path("code").asText()).isEqualTo("DASHBOARD_CHANGED");
    assertThat(utf8(response)).doesNotContain("obsolete-board-result");
    assertThat(refreshAudits(id)).isZero();
    assertThat(call(get(path(id)), null, reader, 200).path("version").asLong(-1)).isEqualTo(1L);
    assertThat(call(post(path(id) + "/refresh"), null, reader, 200).path("version").asLong(-1)).isEqualTo(1L);
    assertThat(refreshAudits(id)).isEqualTo(1);
  }

  @Test void detailReturnsCardsFromTheSameVersionDuringAConcurrentSave() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Old board", Visibility.PROJECT,
        List.of(card("Old card", aggregatedQuestion, "__gm_metric_0"))), owner, 200).path("id").asLong();
    var loadedBoard = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var firstRead = new AtomicBoolean(true);
    doAnswer(invocation -> {
      if (firstRead.getAndSet(false)) {
        loadedBoard.countDown();
        assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
      }
      return invocation.callRealMethod();
    }).when(questionAccess).requireBoardReadable(argThat(board -> board.getId() == id));

    var pool = Executors.newSingleThreadExecutor();
    try {
      var savedDetail = pool.submit(() -> call(get(path(id)), null, reader, 200));
      try {
        assertThat(loadedBoard.await(5, TimeUnit.SECONDS)).isTrue();
        call(put(path(id)), board("New board", Visibility.PROJECT,
            List.of(card("New card", aggregatedQuestion, "__gm_metric_0"))), owner, 200);
      } finally {
        release.countDown();
      }
      JsonNode old = savedDetail.get(10, TimeUnit.SECONDS);
      assertThat(old.path("version").asLong(-1)).isZero();
      assertThat(old.path("name").asText()).isEqualTo("Old board");
      assertThat(old.path("cards").get(0).path("title").asText()).isEqualTo("Old card");
      JsonNode fresh = call(get(path(id)), null, reader, 200);
      assertThat(fresh.path("version").asLong(-1)).isEqualTo(1L);
      assertThat(fresh.path("cards").get(0).path("title").asText()).isEqualTo("New card");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test void sharingRevokedAfterOneCardFinishesHidesThatCardAndKeepsItsNeighbour() throws Exception {
    long pendingQuestion = saveQuestion("Pending", owner);
    long id = call(post("/api/data-platform/dashboards"), board("Shared", Visibility.PROJECT, List.of(
        card("Fast", aggregatedQuestion, "__gm_metric_0"),
        new CardForm("Slow", pendingQuestion, new CardParams(Map.of("name", "slow"), null), view("table", null, null)))), owner, 200)
        .path("id").asLong();
    var bothReady = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    doAnswer(invocation -> {
      PinnedRead result = (PinnedRead) invocation.callRealMethod();
      DatasetQuestion question = invocation.getArgument(0);
      if (question.getId() == aggregatedQuestion) bothReady.countDown();
      return result;
    }).when(runner).run(any(), any(), anyString());
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      PreviewRequest request = invocation.getArgument(1);
      if ("slow".equals(request.filters().get(0).value())) {
        bothReady.countDown();
        assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
        return new PinnedRead(sample("unaffected-neighbour"), Map.of());
      }
      return new PinnedRead(sample("revoked-card-value"), Map.of());
    });
    var response = refreshWhile(id, bothReady, release, () -> call(put("/api/data-platform/questions/" + aggregatedQuestion + "/sharing"),
        new QuestionContract.Sharing(0L, Visibility.PRIVATE, null), owner, 200));
    assertThat(response.getStatus()).isEqualTo(200);
    var results = json.readTree(utf8(response)).path("data").path("cards");
    assertThat(results.get(0).path("status").asText()).isEqualTo("FORBIDDEN");
    assertThat(results.get(0).path("latestVersion").isNull()).isTrue();
    assertThat(utf8(response)).doesNotContain("revoked-card-value");
    assertThat(results.get(1).path("status").asText()).isEqualTo("OK");
    assertThat(results.get(1).path("result").path("rows").get(0).path("name").asText()).isEqualTo("unaffected-neighbour");
  }

  private MockHttpServletResponse refreshWhile(long board, CountDownLatch ready, CountDownLatch release,
      Callable<?> change) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      var refresh = pool.submit(() -> perform(post(path(board) + "/refresh"), null, reader));
      try {
        assertThat(ready.await(5, TimeUnit.SECONDS)).as("source and the completed card reached their checkpoints").isTrue();
        change.call();
      } finally {
        release.countDown();
      }
      return refresh.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test void aChangedMaskDiscardsAlreadyProjectedDetail() throws Exception {
    long question = call(post("/api/data-platform/questions"), plainQuestionForm("Details", 0), owner, 200).path("id").asLong();
    var detail = new CardForm("Detail", question, null, view("table", null, null));
    long id = call(post("/api/data-platform/dashboards"), board("Shared", Visibility.PROJECT, List.of(detail)), owner, 200)
        .path("id").asLong();
    var projected = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(executor.readPinnedForDelivery(eq(dataset), any(), any(), anyString())).thenAnswer(invocation -> {
      var projection = fieldAccess.viewDecisions(dataset, List.of("name"));
      Decision name = projection.get("name");
      if (name.masked()) return new PinnedRead(sample("[REDACTED]"), projection);
      var result = new PinnedRead(sample("private-value"), projection);
      projected.countDown();
      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
      return result;
    });

    var response = refreshWhile(id, projected, release, () -> call(put("/api/security/fields"),
        Map.of("resourceKind", "dataset:" + dataset, "fieldName", "name", "classification", "PII", "masked", true, "maskPattern", "FULL"), admin, 200));
    assertThat(response.getStatus()).isEqualTo(200);
    var card = json.readTree(utf8(response)).path("data").path("cards").get(0);
    assertThat(card.path("status").asText()).isEqualTo("FAILED");
    assertThat(card.path("result").isNull()).isTrue();
    assertThat(utf8(response)).doesNotContain("private-value");
    var fresh = call(post(path(id) + "/refresh"), null, reader, 200).path("cards").get(0);
    assertThat(fresh.path("status").asText()).isEqualTo("OK");
    assertThat(fresh.path("result").path("rows").get(0).path("name").asText()).isEqualTo("[REDACTED]");
  }

  private ReadResult sample(String value) {
    return new ReadResult(List.of(new Field("name", ValueType.STRING, false)), List.of(Map.of("name", value)), false, "COMPLETE", 1);
  }

  @Test void revalidateUpgradesDriftedCardsAfterServerSideChecks() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("Card", aggregatedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    call(put("/api/data-platform/questions/" + aggregatedQuestion), questionForm("Aggregated v2", 0), owner, 200);
    long cardId = call(get(path(id)), null, owner, 200).path("cards").get(0).path("id").asLong();
    call(post(path(id) + "/cards/" + cardId + "/revalidate"), null, reader, 403);
    JsonNode upgraded = call(post(path(id) + "/cards/" + cardId + "/revalidate"), null, owner, 200);
    assertThat(upgraded.path("cards").get(0).path("questionVersion").asLong()).isEqualTo(1L);
    assertThat(upgraded.path("version").asLong()).isEqualTo(1L);
    call(put(path(id)), board("Stale", Visibility.PROJECT, List.of()), owner, 409);
    JsonNode refreshed = call(post(path(id) + "/refresh"), null, reader, 200);
    assertThat(refreshed.path("version").asLong(-1)).isEqualTo(1L);
    assertThat(refreshed.path("cards").get(0).path("status").asText()).isEqualTo("OK");
    // Revalidation must not succeed against a definition the card no longer fits.
    call(put("/api/data-platform/questions/" + aggregatedQuestion), plainQuestionForm("No metrics", 1), owner, 200);
    call(post(path(id) + "/cards/" + cardId + "/revalidate"), null, owner, 400);
  }

  @Test void questionDeleteIsBlockedByCardReferences() throws Exception {
    long id = call(post("/api/data-platform/dashboards"), board("Board", Visibility.PROJECT,
        List.of(card("Card", aggregatedQuestion, "__gm_metric_1"))), owner, 200).path("id").asLong();
    JsonNode references = call(get("/api/data-platform/questions/" + aggregatedQuestion + "/references"), null, owner, 200);
    assertThat(references.path("dashboards").asLong()).isEqualTo(1L);
    assertThat(references.path("cards").asLong()).isEqualTo(1L);
    call(delete("/api/data-platform/questions/" + aggregatedQuestion).param("version", "0"), null, owner, 400);
    assertThat(questions.findByTenantIdAndId(1, aggregatedQuestion)).isPresent();
    // Removing the card frees the question; the board itself survives.
    call(put(path(id)).param("version", "0"), board("Board", Visibility.PROJECT, List.of()), owner, 200);
    call(delete("/api/data-platform/questions/" + aggregatedQuestion).param("version", "0"), null, owner, 200);
    assertThat(questions.findByTenantIdAndId(1, aggregatedQuestion)).isEmpty();
    assertThat(boards.findByTenantIdAndId(1, id)).isPresent();
  }

  private String path(long id) { return "/api/data-platform/dashboards/" + id; }
  private Form board(String name, Visibility visibility, List<CardForm> cardForms) {
    return new Form(name, "Description", game, visibility, null, 0, cardForms);
  }
  private CardForm card(String title, long questionId, String metric) {
    return new CardForm(title, questionId, null, view("table", null, metric));
  }
  private QuestionContract.Visualization view(String view, String group, String metric) {
    return new QuestionContract.Visualization(view, group, metric);
  }
  private long saveQuestion(String name, String token) throws Exception {
    return saveQuestion(name, token, QuestionContract.Visibility.PROJECT);
  }
  private long saveQuestion(String name, String token, QuestionContract.Visibility visibility) throws Exception {
    return call(post("/api/data-platform/questions"), questionForm(name, 0, visibility), token, 200).path("id").asLong();
  }
  private QuestionContract.Form questionForm(String name, long version) {
    return questionForm(name, version, QuestionContract.Visibility.PROJECT);
  }
  private QuestionContract.Form questionForm(String name, long version, QuestionContract.Visibility visibility) {
    return new QuestionContract.Form(name, "Description", dataset, aggregatedDefinition, visibility, null, version);
  }
  private QuestionContract.Form plainQuestionForm(String name, long version) {
    return new QuestionContract.Form(name, "Description", dataset,
        new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20),
        QuestionContract.Visibility.PROJECT, null, version);
  }
  private long otherGameQuestion() throws Exception {
    long otherGame = otherGame();
    long otherDataset = call(post("/api/data-platform/datasets"), new DatasetForm(otherGame, "others", "Others",
        List.of(new Field("name", ValueType.STRING, false)), 0), admin, 200).path("id").asLong();
    stubPlanner(otherDataset, "Others");
    return call(post("/api/data-platform/questions"), new QuestionContract.Form("Foreign", "", otherDataset,
        new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20),
        QuestionContract.Visibility.PROJECT, null, 0), owner, 200).path("id").asLong();
  }
  private long grant(String username) throws Exception {
    return call(post("/api/data-platform/grants"), new GrantForm(dataset, "USER", username, any), admin, 200).path("id").asLong();
  }
  private long otherGame() {
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(UUID.randomUUID().toString()); project.setName("Other");
    return games.save(project).getId();
  }
  private final Map<String, Long> identities = new HashMap<>();
  private String login(String name, String role) throws Exception {
    User user = new User(); user.setUsername(name); user.setPassword(encoder.encode("dashboard-test-password")); user.setRole(role); user.setTenantId(1L);
    user = users.save(user);
    String token = call(post("/api/auth/login"), Map.of("username", name, "password", "dashboard-test-password"), null, 200).path("token").asText();
    identities.put(token, user.getId()); return token;
  }
  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var actions = mvc.perform(request);
    if (System.getProperty("debug.mvc") != null) actions.andDo(org.springframework.test.web.servlet.result.MockMvcResultHandlers.print());
    return actions.andReturn().getResponse();
  }
  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", redacted(response))
        .isEqualTo(expected);
    return json.readTree(utf8(response)).path("data");
  }

  /** MockMvc decodes the body as ISO-8859-1 by default; Chinese assertions must parse UTF-8 bytes. */
  private String utf8(org.springframework.mock.web.MockHttpServletResponse response) {
    return new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }

  /** Failure-message variant that never leaks tokens into assertion output. */
  private String redacted(org.springframework.mock.web.MockHttpServletResponse response) {
    return utf8(response).replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\"");
  }
}
