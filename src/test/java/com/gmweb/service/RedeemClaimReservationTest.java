package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Zone;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.RedeemClaimRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.RedeemClaimService.GameIdentity;
import com.gmweb.service.RedeemClaimService.Reservation;
import com.gmweb.service.RedeemRewardGateway.Binding;
import com.gmweb.service.RedeemRewardGateway.Delivery;
import com.gmweb.service.RedeemRewardGateway.Outcome;
import com.gmweb.service.RedeemRewardGateway.Receipt;
import com.gmweb.web.OperationConflictException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class RedeemClaimReservationTest {
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired ZoneRepository zones;
  @Autowired RedeemClaimRepository ledger;
  @Autowired RedeemCodeManagementService batches;
  @Autowired RedeemClaimService claims;
  @Autowired RedeemRewardLedger rewardLedger;
  @Autowired RedeemRewardDispatchService dispatch;
  @Autowired AuditService audit;
  @Autowired ObjectProvider<RedeemRewardGateway> gateways;
  @MockBean RedeemRewardGateway gateway;

  private long gameId;
  private long environmentId;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_REDEEM_CLAIM_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach
  void fixture() {
    TenantContext.set(1L);
    var game = new Game();
    game.setTenantId(1L);
    game.setName("Redeem fixture");
    game.setGameKey("redeem-" + UUID.randomUUID());
    gameId = games.save(game).getId();
    environmentId = createEnvironment("test");
    TenantContext.setGame(gameId);
    TenantContext.setEnvironment(environmentId);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void onlyOneOfTwentyConcurrentPlayersCanReserveTheLastUse() throws Exception {
    String code = code();
    long batch = issue(code, Map.of(), true);
    List<Reservation> successes = race(20, index -> () -> reserve(player("p" + index), code, "request-" + index));

    assertThat(successes).hasSize(1);
    var row = ledger.findById(successes.get(0).claimId()).orElseThrow();
    assertThat(row.getStatus()).isEqualTo("RESERVED");
    assertThat(row.getRewardKey()).isEqualTo("starter");
    assertThat(row.getRewardVersion()).isEqualTo("3");
    assertThat(batches.stats(batch)).containsEntry("available", 0L).containsEntry("reservedCount", 1L)
        .containsEntry("usedCount", 0L);
  }

  @Test
  void concurrentReuseAcrossDifferentCodesReservesOnlyTheWinningCode() throws Exception {
    String left = code(), right = code();
    long first = issue(left, Map.of(), true), second = issue(right, Map.of(), true);
    var successes = race(2, index -> () -> reserve(player("p" + index), index == 0 ? left : right, "same-key"));
    assertThat(successes).hasSize(1);
    assertThat((long) batches.stats(first).get("reservedCount") + (long) batches.stats(second).get("reservedCount")).isOne();
  }

  @Test
  void replayIsStableAndExtraRequestsObeyThePerPlayerLimit() {
    String code = code();
    long batch = issue(code, Map.of("maxUses", 4), true);
    Reservation first = reserve(player("one"), code, "original");
    assertThat(reserve(player("one"), code, "original")).isEqualTo(first);
    assertThatThrownBy(() -> reserve(player("two"), code, "original"))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("请求标识");
    assertThatThrownBy(() -> reserve(player("one"), code, "different"))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("领取上限");
    assertThat(reserve(player("two"), code, "different").claimId()).isNotEqualTo(first.claimId());
    batches.invalidate(batch, "fixture", "issuer");
    assertThat(reserve(player("one"), code, "original")).isEqualTo(first);
    assertThatThrownBy(() -> reserve(player("three"), code, "invalidated")).isInstanceOf(OperationConflictException.class);
    assertThat(batches.stats(batch)).containsEntry("reservedCount", 2L).containsEntry("usedCount", 0L);
  }

  @Test
  void requiresApprovedUnexpiredCodeAndExactGameScope() {
    String code = code();
    var zone = new Zone();
    zone.setName("redeem-zone-" + UUID.randomUUID());
    zone.setGameId(gameId);
    zone.setEnvironmentId(environmentId);
    long zoneId = zones.save(zone).getId();
    long batch = issue(code, Map.of("maxUses", 4, "channels", "store", "platforms", "ios", "zoneIds", "" + zoneId), false);
    var allowed = new GameIdentity(gameId, environmentId, "one", zoneId, "store", "ios");
    assertThatThrownBy(() -> reserve(allowed, code, "unapproved")).isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> batches.approve(batch, "issuer")).hasMessageContaining("own batch");
    batches.approve(batch, "reviewer");
    assertThatThrownBy(() -> reserve(player("one"), code, "wrong-scope")).isInstanceOf(OperationConflictException.class);
    long otherEnvironment = createEnvironment("other");
    var wrong = new GameIdentity(gameId, otherEnvironment, "one", null, "store", "ios");
    assertThatThrownBy(() -> reserve(wrong, code, "wrong-env")).isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> reserve(allowed, code.toLowerCase(), "wrong-case")).isInstanceOf(OperationConflictException.class);
    assertThat(reserve(allowed, code, "right-scope").status()).isEqualTo("RESERVED");

    Instant past = Instant.now().minusSeconds(120);
    String expired = code();
    issue(expired, Map.of("startsAt", past.toString(), "expiresAt", past.plusSeconds(60).toString()), true);
    assertThatThrownBy(() -> reserve(allowed, expired, "expired")).isInstanceOf(OperationConflictException.class);
  }

  @Test
  void competingDispatchersSendOnlyOnceAndAReceiptSettlesTheReservation() throws Exception {
    String code = code();
    long batch = issue(code, Map.of(), true);
    Reservation pending = reserve(player("applied"), code, "apply");
    Binding binding = binding("binding-1");
    when(binding.grant(any())).thenAnswer(invocation -> applied(invocation.getArgument(0)));

    race(12, index -> () -> new Reservation(pending.claimId(), dispatch.dispatch(pending.claimId())));
    verify(binding, times(1)).grant(any());
    assertThat(reserve(player("applied"), code, "apply").status()).isEqualTo("APPLIED");
    assertThat(batches.stats(batch)).containsEntry("reservedCount", 0L).containsEntry("usedCount", 1L);
    assertThat(audit.search(null, "REDEEM_DELIVERY_APPLIED", "" + pending.claimId(), null, null)).hasSize(1);
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("APPLIED");
    verify(binding, never()).inspect(any());
  }

  @Test
  void lostGrantResponseHoldsTheUseUntilTheOriginalGameLedgerConfirmsIt() throws Exception {
    String code = code();
    long batch = issue(code, Map.of(), true);
    Reservation pending = reserve(player("uncertain"), code, "lose");
    Binding binding = binding("binding-1");
    var gameLedger = new ConcurrentHashMap<String, Receipt>();
    when(binding.grant(any())).thenAnswer(invocation -> {
      Delivery delivery = invocation.getArgument(0);
      gameLedger.putIfAbsent(delivery.operationId(), applied(delivery));
      throw new IllegalStateException("response lost after application");
    });

    assertThat(dispatch.dispatch(pending.claimId())).isEqualTo("UNKNOWN");
    assertThat(dispatch.dispatch(pending.claimId())).isEqualTo("UNKNOWN");
    assertThat(batches.stats(batch)).containsEntry("reservedCount", 1L).containsEntry("usedCount", 0L);
    assertThatThrownBy(() -> reserve(player("other"), code, "overbook")).isInstanceOf(OperationConflictException.class);
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("UNKNOWN");
    when(binding.inspect(any())).thenAnswer(invocation -> {
      Delivery expected = invocation.getArgument(0);
      return new Receipt(new Delivery(expected.tenantId(), expected.gameId(), expected.environmentId(), expected.claimId(),
          expected.operationId(), expected.playerRef(), expected.rewardKey(), "different-version"), Outcome.REJECTED, "wrong");
    });
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("UNKNOWN");
    Binding changed = binding("binding-2");
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("UNKNOWN");
    verify(changed, never()).inspect(any());
    when(gateway.resolve(1L, gameId, environmentId)).thenReturn(binding);
    doAnswer(invocation -> gameLedger.get(((Delivery) invocation.getArgument(0)).operationId())).when(binding).inspect(any());

    race(8, index -> () -> new Reservation(pending.claimId(), dispatch.reconcile(pending.claimId())));
    verify(binding, times(1)).grant(any());
    assertThat(gameLedger).hasSize(1);
    assertThat(reserve(player("uncertain"), code, "lose").status()).isEqualTo("APPLIED");
    assertThat(batches.stats(batch)).containsEntry("reservedCount", 0L).containsEntry("usedCount", 1L);
    assertThat(audit.search(null, "REDEEM_DELIVERY_APPLIED", "" + pending.claimId(), null, null)).hasSize(1);
  }

  @Test
  void onlyDefinitiveRejectionReleasesTheUseAndAllowsAFreshAttempt() {
    String code = code();
    long batch = issue(code, Map.of(), true);
    Reservation pending = reserve(player("denied"), code, "reject");
    Binding binding = binding("binding-1");
    when(binding.grant(any())).thenAnswer(invocation -> new Receipt(invocation.getArgument(0), Outcome.REJECTED, "game-rejected"));
    assertThat(dispatch.dispatch(pending.claimId())).isEqualTo("REJECTED");
    assertThat(reserve(player("denied"), code, "reject").status()).isEqualTo("REJECTED");
    assertThat(batches.stats(batch)).containsEntry("available", 1L).containsEntry("reservedCount", 0L).containsEntry("usedCount", 0L);
    assertThat(reserve(player("denied"), code, "try-again").claimId()).isNotEqualTo(pending.claimId());
    verify(binding, times(1)).grant(any());
  }

  @Test
  void abandonedDispatchCanBeReconciledButIsNeverSentAgain() {
    String code = code();
    issue(code, Map.of(), true);
    Reservation pending = reserve(player("interrupted"), code, "abandoned");
    assertThat(dispatch.dispatch(pending.claimId())).isEqualTo("RESERVED");
    Binding binding = binding("binding-1");
    Delivery delivery = rewardLedger.start(pending.claimId(), "binding-1");
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("DISPATCHING");
    var row = ledger.findById(pending.claimId()).orElseThrow();
    row.setDispatchedAt(Instant.now().minusSeconds(120));
    ledger.saveAndFlush(row);
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("UNKNOWN");
    when(binding.inspect(delivery)).thenReturn(applied(delivery));
    assertThat(dispatch.reconcile(pending.claimId())).isEqualTo("APPLIED");
    verify(binding, never()).grant(any());
  }

  @Test
  void workerDrainsDurableClaimsAndRestoresTheCallersScope() {
    String code = code();
    long batch = issue(code, Map.of(), true);
    Reservation pending = reserve(player("worker"), code, "worker");
    Binding binding = binding("binding-1");
    when(binding.grant(any())).thenAnswer(invocation -> applied(invocation.getArgument(0)));
    var worker = new RedeemRewardWorker(ledger, dispatch, gateways);
    var scope = TenantContext.snapshot();

    worker.deliver();
    assertThat(TenantContext.snapshot()).isEqualTo(scope);
    assertThat(ledger.findById(pending.claimId()).orElseThrow().getStatus()).isEqualTo("APPLIED");
    assertThat(batches.stats(batch)).containsEntry("reservedCount", 0L).containsEntry("usedCount", 1L);
    verify(binding, times(1)).grant(any());
  }

  private Binding binding(String stamp) {
    Binding binding = org.mockito.Mockito.mock(Binding.class);
    when(binding.stamp()).thenReturn(stamp);
    when(gateway.resolve(1L, gameId, environmentId)).thenReturn(binding);
    return binding;
  }

  private static Receipt applied(Delivery delivery) {
    return new Receipt(delivery, Outcome.APPLIED, "game-" + delivery.operationId());
  }

  private long createEnvironment(String key) {
    var environment = new GameEnvironment();
    environment.setTenantId(1L);
    environment.setGameId(gameId);
    environment.setName("Redeem environment");
    environment.setEnvironmentKey(key);
    return environments.save(environment).getId();
  }

  private long issue(String code, Map<String, Object> extras, boolean approve) {
    var body = new HashMap<String, Object>(Map.of("codeType", "FIXED", "fixedCode", code,
        "approvalRequired", true, "rewardPackageKey", "starter", "rewardVersion", "3"));
    body.putAll(extras);
    long batch = batches.create(body, "batch-" + code, "issuer", environmentId).getId();
    if (approve) batches.approve(batch, "reviewer");
    return batch;
  }

  private GameIdentity player(String name) {
    return new GameIdentity(gameId, environmentId, name, null, "store", "ios");
  }

  private Reservation reserve(GameIdentity identity, String code, String key) {
    return claims.reserve(identity, code, key);
  }

  private String code() {
    return "FIX-" + UUID.randomUUID();
  }

  private List<Reservation> race(int racers, java.util.function.IntFunction<Callable<Reservation>> worker) throws Exception {
    var start = new CyclicBarrier(racers);
    ExecutorService pool = Executors.newFixedThreadPool(racers);
    try {
      var scope = TenantContext.snapshot();
      var work = new ArrayList<Callable<Reservation>>();
      for (int index = 0; index < racers; index++) {
        var action = worker.apply(index);
        work.add(() -> {
          scope.restore();
          try {
            start.await(10, TimeUnit.SECONDS);
            return action.call();
          } catch (OperationConflictException unavailable) {
            return null;
          } finally {
            TenantContext.clear();
          }
        });
      }
      var successes = new ArrayList<Reservation>();
      for (var result : pool.invokeAll(work, 30, TimeUnit.SECONDS)) {
        var reservation = result.get();
        if (reservation != null) successes.add(reservation);
      }
      return successes;
    } finally {
      pool.shutdownNow();
    }
  }
}
