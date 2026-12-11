package com.gmweb.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * test-only 发布/混跑门禁评估器（QUOTA-GOVERNANCE QG-4 / R1，设计 R2 §4.7）。
 *
 * <p>它只回答发布编排器交给它的问题：给定一份节点快照，当前步骤（迁移前对齐、P2 混跑、收紧、
 * 回滚）是否允许继续。输入全部来自调用方，输出是允许/拒绝与可记录的原因；本类不读数据库、
 * 不写审计、不启动线程，也不是生产发布入口。生产 D 仍以 {@code platform_export_settings}
 * 单行为唯一真源，门禁不缓存也不改写它。
 *
 * <p>规则来自设计 R2 §4.7：
 *
 * <ul>
 *   <li>迁移前：所有旧实例的本地 {@code DATA_PLATFORM_EXPORT_DAILY_ROWS} 必须已对齐到 seed V；</li>
 *   <li>P2 混跑：任一旧版本实例仍在线时禁止收紧 D；旧实例数为 0 才允许设置写收紧；</li>
 *   <li>P2 之后的节点必须读取数据库真源，不能再按实例配置裁决；</li>
 *   <li>回滚：目标实例的本地配置必须不低于当前 D，否则回滚后会出现“旧上限低于已提交用量”。</li>
 * </ul>
 */
final class QuotaRollingGate {

  enum Phase {
    PRE_MIGRATION,
    MIXED,
    POST_MIGRATION,
    ROLLBACK
  }

  enum Version {
    P_MINUS_1,
    P1,
    P2,
    P3,
    P4;

    /** P2 起每次裁决都从 platform_export_settings 锁定读取，不再使用实例配置。 */
    boolean readsDatabase() {
      return compareTo(P2) >= 0;
    }
  }

  record Node(String instanceId, Version version, long localDefaultRows, boolean databaseBacked) {
    Node {
      if (instanceId == null || instanceId.isBlank())
        throw new IllegalArgumentException("instanceId is required");
      Objects.requireNonNull(version, "version");
      if (localDefaultRows <= 0)
        throw new IllegalArgumentException("localDefaultRows must be positive");
    }
  }

  record Snapshot(
      Phase phase,
      long seedDefaultRows,
      long databaseDefaultRows,
      long rollbackTargetDefaultRows,
      List<Node> nodes) {
    Snapshot {
      Objects.requireNonNull(phase, "phase");
      if (seedDefaultRows <= 0) throw new IllegalArgumentException("seedDefaultRows must be positive");
      if (databaseDefaultRows <= 0)
        throw new IllegalArgumentException("databaseDefaultRows must be positive");
      nodes = List.copyOf(nodes == null ? List.of() : nodes);
    }
  }

  record Decision(boolean allowed, List<String> reasons, java.time.Instant evaluatedAt) {
    Decision {
      reasons = List.copyOf(reasons);
    }

    String summary() {
      return evaluatedAt
          + " "
          + (allowed ? "ALLOWED" : "REJECTED")
          + " "
          + String.join("；", reasons);
    }
  }

  private QuotaRollingGate() {}

  /** 一条可直接写入发布记录的输入快照描述（时间与结果由 {@link Decision#summary()} 给出）。 */
  static String describe(Snapshot snapshot) {
    return "phase="
        + snapshot.phase()
        + " seed="
        + snapshot.seedDefaultRows()
        + " d="
        + snapshot.databaseDefaultRows()
        + " rollbackTarget="
        + snapshot.rollbackTargetDefaultRows()
        + " nodes="
        + snapshot.nodes();
  }

  static Decision evaluate(Snapshot snapshot) {
    List<String> reasons = new ArrayList<>();
    if (snapshot.nodes().isEmpty()) reasons.add("没有节点快照，无法证明混跑状态");

    Set<String> seen = new HashSet<>();
    for (Node node : snapshot.nodes()) {
      if (!seen.add(node.instanceId())) reasons.add("重复实例 " + node.instanceId());
      if (node.version().readsDatabase() && !node.databaseBacked())
        reasons.add("实例 " + node.instanceId() + "（" + node.version() + "）仍按实例配置读取 D");
    }

    long oldInstances =
        snapshot.nodes().stream().filter(node -> !node.version().readsDatabase()).count();

    switch (snapshot.phase()) {
      case PRE_MIGRATION -> {
        if (oldInstances != snapshot.nodes().size())
          reasons.add("迁移前不应存在已升级实例");
        addSeedMismatches(snapshot, reasons);
      }
      case MIXED -> {
        addSeedMismatches(snapshot, reasons);
        boolean tightening = snapshot.databaseDefaultRows() < snapshot.seedDefaultRows();
        if (tightening && oldInstances > 0)
          reasons.add(
              "收紧 D 到 "
                  + snapshot.databaseDefaultRows()
                  + " 时仍有 "
                  + oldInstances
                  + " 个旧版本实例在线");
      }
      case POST_MIGRATION -> {
        if (oldInstances > 0) reasons.add("迁移后阶段仍有 " + oldInstances + " 个旧版本实例");
      }
      case ROLLBACK -> {
        if (snapshot.databaseDefaultRows() > snapshot.rollbackTargetDefaultRows())
          reasons.add(
              "回滚目标本地配置 "
                  + snapshot.rollbackTargetDefaultRows()
                  + " 低于当前 D "
                  + snapshot.databaseDefaultRows());
      }
    }

    return new Decision(reasons.isEmpty(), reasons, java.time.Instant.now());
  }

  /** 迁移前与混跑阶段：旧实例仍按本地配置裁决，必须与 seed V 完全一致。 */
  private static void addSeedMismatches(Snapshot snapshot, List<String> reasons) {
    for (Node node : snapshot.nodes()) {
      if (node.version().readsDatabase()) continue;
      if (node.localDefaultRows() != snapshot.seedDefaultRows())
        reasons.add(
            "旧实例 "
                + node.instanceId()
                + " 本地配置 "
                + node.localDefaultRows()
                + " 与 seed "
                + snapshot.seedDefaultRows()
                + " 不一致");
    }
  }
}
