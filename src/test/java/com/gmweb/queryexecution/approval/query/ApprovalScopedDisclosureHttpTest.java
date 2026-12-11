package com.gmweb.queryexecution.approval.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Zone;
import com.gmweb.queryexecution.approval.query.ApprovalDetailView.ValueScope;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetRepository;
import com.gmweb.security.JwtService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
@TestPropertySource(properties = "app.platform.query.approval-approved-ttl-seconds=900")
class ApprovalScopedDisclosureHttpTest extends AbstractApprovalQueryH2Test {
  private static final String JOB = "/api/data-platform/jobs/{id}";

  @Autowired MockMvc mvc;
  @Autowired JwtService jwt;
  @Autowired DatasetRepository datasets;
  @Autowired GameEnvironmentRepository environments;
  @Autowired ZoneRepository zones;

  @ParameterizedTest
  @EnumSource(value = ValueScope.class, names = {"GAME", "ENVIRONMENT", "ZONE"})
  void exactGrantRevealsValuesAndRevocationHidesThem(ValueScope scopeType) throws Exception {
    var target = target(activeGame(tenant));
    long job = scopedJob(target.game(), OWNER, spec(target));
    long id = switch (scopeType) {
      case GAME -> target.game();
      case ENVIRONMENT -> target.environment();
      case ZONE -> target.zone();
      default -> throw new AssertionError(scopeType);
    };
    grant(exportApprove);
    long scope = scope(tenant, scopeType.name(), Long.toString(id));
    assign(scope);

    mvc.perform(get(JOB, job).header("Authorization", token()).header("X-Game", activeGame(tenant)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.data.approval.valueScope").value(scopeType.name()))
        .andExpect(jsonPath("$.data.approval.query.filters[0].value").value(SENTINEL))
        .andExpect(jsonPath("$.data.approval.query.filters[1].candidates[0]").value(101));

    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", scope);
    assign(scope(tenant, "GAME", Long.toString(activeGame(tenant))));
    assertRedacted(job);
  }

  @Test void aNarrowGrantLeavesPendingAndDecisionEligibilityAtTenantLevel() throws Exception {
    var covered = target(activeGame(tenant));
    var uncovered = target(activeGame(tenant));
    long visible = scopedJob(covered.game(), OWNER, spec(covered));
    long hidden = scopedJob(uncovered.game(), OWNER, spec(uncovered));
    long own = scopedJob(covered.game(), ACTOR, spec(covered));
    grant(exportApprove);
    assign(scope(tenant, "GAME", Long.toString(covered.game())));

    assertRedacted(hidden);
    String list = mvc.perform(get("/api/data-platform/approvals/pending").header("Authorization", token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[*].id", org.hamcrest.Matchers.containsInAnyOrder((int) visible, (int) hidden)))
        .andReturn().getResponse().getContentAsString();
    assertThat(list).doesNotContain(SENTINEL, "candidates");
    decide(hidden).andExpect(status().isOk()).andExpect(jsonPath("$.data.approvalState").value("REJECTED"));
    decide(own).andExpect(status().isForbidden());
  }

  @Test void frozenIdsRequireValidParentageAndExactEncoding() throws Exception {
    var target = target(activeGame(tenant));
    var other = target(activeGame(tenant));
    grant(exportApprove);
    assign(scope(tenant, "GAME", Long.toString(target.game())));

    var mismatchedZone = spec(target);
    context(mismatchedZone).put("zoneId", other.zone());
    assertRedacted(scopedJob(target.game(), OWNER, mismatchedZone));
    var mismatchedEnvironment = spec(target);
    context(mismatchedEnvironment).put("environmentId", other.environment());
    assertRedacted(scopedJob(target.game(), OWNER, mismatchedEnvironment));
    assertRedacted(scopedJob(target.game(), OWNER, spec(other)));

    var decimal = spec(target);
    context(decimal).put("zoneId", target.zone() + 0.1);
    assertRedacted(scopedJob(target.game(), OWNER, decimal));
    String exactZone = "\"zoneId\":" + target.zone();
    String duplicate = spec(target).toString().replace(exactZone, "\"zoneId\":0," + exactZone);
    long malformed = insertJob(tenant, target.game(), OWNER, "QUEUED", "PENDING", Instant.now().plusSeconds(3600),
        FINGERPRINT, RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(), duplicate);
    var rejection = mvc.perform(get(JOB, malformed).header("Authorization", token()))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_FACTS_CORRUPT"))
        .andReturn().getResponse();
    assertThat(rejection.getContentAsString()).doesNotContain(SENTINEL);
    var missingContext = spec(target);
    ((ObjectNode) missingContext.path("definition")).putNull("context");
    assertRedacted(scopedJob(target.game(), OWNER, missingContext));
  }

  @Test void zoneOnlySnapshotCannotBorrowAnEnvironmentGrant() throws Exception {
    var target = target(activeGame(tenant));
    var zoneOnly = spec(target);
    context(zoneOnly).putNull("environmentId");
    long job = scopedJob(target.game(), OWNER, zoneOnly);
    grant(exportApprove);
    assign(scope(tenant, "ENVIRONMENT", Long.toString(target.environment())));
    assign(scope(tenant, "ZONE", "0" + target.zone()));
    assertRedacted(job);
    assign(scope(tenant, "ZONE", Long.toString(target.zone())));
    mvc.perform(get(JOB, job).header("Authorization", token())).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.approval.valueScope").value("ZONE"));
  }

  private void assertRedacted(long job) throws Exception {
    var response = mvc.perform(get(JOB, job).header("Authorization", token())).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.approval.valuesVisible").value(false))
        .andExpect(jsonPath("$.data.approval.query.filters[0].value").doesNotExist())
        .andExpect(jsonPath("$.data.approval.query.filters[1].candidates").doesNotExist())
        .andReturn().getResponse();
    assertThat(response.getContentAsString()).doesNotContain(SENTINEL);
  }

  private org.springframework.test.web.servlet.ResultActions decide(long job) throws Exception {
    return mvc.perform(post(JOB + "/reject", job).header("Authorization", token())
        .contentType(MediaType.APPLICATION_JSON).content("{\"approvalFingerprint\":\"" + FINGERPRINT + "\"}"));
  }

  private String token() {
    return "Bearer " + jwt.issue(users.findByUsernameAndTenantId(ACTOR, tenant).orElseThrow());
  }

  private Target target(long game) {
    var dataset = new Dataset();
    dataset.setTenantId(tenant);
    dataset.setGameId(game);
    dataset.setName("Scope fixture");
    dataset.setKey("p8_fixture");
    dataset.setFieldsJson("[]");
    var environment = new GameEnvironment();
    environment.setTenantId(tenant);
    environment.setGameId(game);
    environment.setName("Scope fixture");
    environment.setEnvironmentKey("p8_fixture");
    long environmentId = environments.save(environment).getId();
    var zone = new Zone();
    zone.setTenantId(tenant);
    zone.setGameId(game);
    zone.setEnvironmentId(environmentId);
    zone.setName("p8-" + UUID.randomUUID());
    return new Target(game, datasets.save(dataset).getId(), environmentId, zones.save(zone).getId());
  }

  private ObjectNode spec(Target target) throws Exception {
    var spec = (ObjectNode) json.readTree(specJson());
    spec.put("datasetId", target.dataset());
    ((ObjectNode) spec.path("stamp")).put("datasetId", target.dataset());
    context(spec).put("environmentId", target.environment()).put("zoneId", target.zone());
    return spec;
  }

  private static ObjectNode context(ObjectNode spec) {
    return (ObjectNode) spec.path("definition").path("context");
  }

  private long scopedJob(long jobGame, String owner, ObjectNode spec) {
    return insertJob(tenant, jobGame, owner, "QUEUED", "PENDING", Instant.now().plusSeconds(3600),
        FINGERPRINT, RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(), spec.toString());
  }

  private record Target(long game, long dataset, long environment, long zone) {}
}
