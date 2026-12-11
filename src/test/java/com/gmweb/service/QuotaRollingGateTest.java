package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.service.QuotaRollingGate.Decision;
import com.gmweb.service.QuotaRollingGate.Node;
import com.gmweb.service.QuotaRollingGate.Phase;
import com.gmweb.service.QuotaRollingGate.Snapshot;
import com.gmweb.service.QuotaRollingGate.Version;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 混跑/灰度/回滚门禁（QUOTA-GOVERNANCE QG-4 R1，设计 R2 §4.7）。
 *
 * <p>正例证明顺序可推进；三个反例分别覆盖：配置不一致、旧实例未清零就收紧、回滚目标低于当前 D。
 * 这些是发布协议的 test-only 判定，不冒充生产部署已完成。
 */
class QuotaRollingGateTest {
  private static final long SEED = 1_000L;

  /** 每次判定都把输入、时间、结果与失败原因写成一行证据。 */
  private static Decision judge(Snapshot snapshot) {
    Decision decision = QuotaRollingGate.evaluate(snapshot);
    System.out.println(
        "[qg4-gate] " + QuotaRollingGate.describe(snapshot) + " -> " + decision.summary());
    return decision;
  }

  @Test
  void alignedPreMigrationConfigurationIsAllowed() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.PRE_MIGRATION,
                SEED,
                SEED,
                SEED,
                List.of(
                    new Node("old-a", Version.P_MINUS_1, SEED, false),
                    new Node("old-b", Version.P_MINUS_1, SEED, false))));

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reasons()).isEmpty();
    assertThat(decision.summary()).contains("ALLOWED").doesNotContain("REJECTED");
  }

  @Test
  void mismatchedLegacyConfigurationBlocksTheSequence() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.PRE_MIGRATION,
                SEED,
                SEED,
                SEED,
                List.of(
                    new Node("old-a", Version.P_MINUS_1, 100, false),
                    new Node("old-b", Version.P_MINUS_1, SEED, false))));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reasons())
        .singleElement()
        .asString()
        .contains("old-a")
        .contains("本地配置 100")
        .contains("与 seed 1000 不一致");
  }

  /** 卡片点名的反例：旧节点 V=100、新节点 V=1000，拒绝进入收紧。 */
  @Test
  void legacyHundredAndUpgradedThousandCannotProceedToTightening() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.MIXED,
                SEED,
                500,
                SEED,
                List.of(
                    new Node("old-a", Version.P_MINUS_1, 100, false),
                    new Node("new-a", Version.P2, SEED, true))));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reasons())
        .anySatisfy(
            reason ->
                assertThat(reason)
                    .contains("old-a")
                    .contains("本地配置 100")
                    .contains("与 seed 1000 不一致"));
    assertThat(decision.reasons())
        .anySatisfy(reason -> assertThat(reason).contains("收紧 D 到 500"));
  }

  @Test
  void tighteningWhileAnOldInstanceIsStillRunningIsRejected() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.MIXED,
                1_000,
                500,
                1_000,
                List.of(
                    new Node("old-a", Version.P_MINUS_1, 1_000, false),
                    new Node("new-a", Version.P2, 1_000, true))));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reasons())
        .singleElement()
        .asString()
        .contains("收紧 D 到 500")
        .contains("1 个旧版本实例在线");
  }

  @Test
  void tighteningAfterOldInstancesReachZeroIsAllowed() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.MIXED,
                1_000,
                500,
                1_000,
                List.of(new Node("new-a", Version.P4, 1_000, true))));

    assertThat(decision.allowed()).isTrue();
  }

  @Test
  void upgradedNodeStillReadingLocalConfigurationIsRejected() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.POST_MIGRATION,
                1_000,
                1_000,
                1_000,
                List.of(new Node("new-a", Version.P3, 1_000, false))));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reasons())
        .singleElement()
        .asString()
        .contains("仍按实例配置读取 D");
  }

  @Test
  void rollbackBelowCurrentDefaultIsRejected() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.ROLLBACK,
                1_000,
                1_000,
                500,
                List.of(new Node("target", Version.P_MINUS_1, 500, false))));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reasons())
        .anySatisfy(
            reason ->
                assertThat(reason)
                    .contains("回滚目标本地配置 500")
                    .contains("低于当前 D 1000"));
  }

  @Test
  void rollbackToAnEqualOrHigherConfigurationIsAllowed() {
    Decision decision =
        judge(
            new Snapshot(
                Phase.ROLLBACK,
                1_000,
                500,
                1_000,
                List.of(new Node("target", Version.P_MINUS_1, 1_000, false))));

    assertThat(decision.allowed()).isTrue();
  }
}
