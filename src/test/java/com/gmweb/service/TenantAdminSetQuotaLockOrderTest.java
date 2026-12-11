package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.TenantQuota;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.TeamMemberRepository;
import com.gmweb.repo.TeamRepository;
import com.gmweb.repo.TenantLifecycleEventRepository;
import com.gmweb.repo.TenantMemberRepository;
import com.gmweb.repo.TenantQuotaRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * 疑问（QUOTA-GOVERNANCE QG-2，设计 R2 §5、§6 M1/M9/M10）：{@code setQuota} 是否在**任何**
 * tenant_quotas 读取/写入与审计之前取得当前租户行锁，且失败路径不留下 quota/audit 副作用？
 *
 * <p>证据类型：窄范围交互证据（Mockito 顺序/参数）。它证明调用次序与租户 ID，**不**证明跨连接
 * 互斥或 MySQL 方言；真实锁行为由 {@code TenantQuotaSetQuotaLockH2Test} 的 H2 用例与 QG-3 承接。
 */
class TenantAdminSetQuotaLockOrderTest {
  private static final long TENANT = 4242L;
  private static final String KEY = "export_rows_per_day";
  private static final String ACTOR = "qg2-actor";

  private final TenantRepository tenants = mock(TenantRepository.class);
  private final TenantQuotaRepository quotas = mock(TenantQuotaRepository.class);
  private final TenantLifecycleEventRepository lifecycleEvents = mock(TenantLifecycleEventRepository.class);
  private final GameRepository games = mock(GameRepository.class);
  private final GameEnvironmentRepository environments = mock(GameEnvironmentRepository.class);
  private final TeamRepository teams = mock(TeamRepository.class);
  private final TeamMemberRepository teamMembers = mock(TeamMemberRepository.class);
  private final TenantMemberRepository members = mock(TenantMemberRepository.class);
  private final AuditService audit = mock(AuditService.class);
  private final TenantRowLock tenantLock = mock(TenantRowLock.class);

  private TenantAdminService admin;

  @BeforeEach
  void setUp() {
    admin =
        new TenantAdminService(
            tenants, quotas, lifecycleEvents, games, environments, teams, teamMembers, members, audit, tenantLock,
            mock(GamePlayerLookup.class));
    TenantContext.set(TENANT);
    when(quotas.save(any(TenantQuota.class))).thenAnswer(invocation -> invocation.getArgument(0));
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void takesTheCurrentTenantRowLockBeforeReadingOrWritingTheQuota() {
    TenantQuota existing = quota(KEY, 10);
    when(quotas.findByTenantIdAndQuotaKey(TENANT, KEY)).thenReturn(Optional.of(existing));
    when(quotas.exportUsage(TENANT, DailyExportQuota.today())).thenReturn(10L);

    TenantQuota saved = admin.setQuota(KEY, 100, true, ACTOR);

    InOrder order = inOrder(tenantLock, quotas, audit);
    order.verify(tenantLock).lock(TENANT);
    order.verify(quotas).findByTenantIdAndQuotaKey(TENANT, KEY);
    order.verify(quotas).exportUsage(TENANT, DailyExportQuota.today());
    order.verify(quotas).save(existing);
    order.verify(audit).record(ACTOR, "QUOTA_UPDATED", KEY, "limit=100,enforced=true");
    order.verifyNoMoreInteractions();

    assertThat(saved.getTenantId()).isEqualTo(TENANT);
    assertThat(saved.getLimitValue()).isEqualTo(100);
    assertThat(saved.getUsedValue()).isEqualTo(10);
    assertThat(saved.isEnforced()).isTrue();
    verify(tenantLock, times(1)).lock(TENANT);
  }

  @Test
  void lockFailureStopsBeforeAnyQuotaReadOrAuditWrite() {
    doThrow(new IllegalStateException("当前租户不存在，无法获取租户锁"))
        .when(tenantLock)
        .lock(TENANT);

    assertThatThrownBy(() -> admin.setQuota(KEY, 100, true, ACTOR))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("租户锁");

    verifyNoInteractions(quotas, audit);
  }

  @Test
  void negativeLimitIsRejectedAfterTheLockWithoutSaveOrAudit() {
    when(quotas.findByTenantIdAndQuotaKey(TENANT, KEY)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> admin.setQuota(KEY, -1, true, ACTOR))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Quota limit cannot be negative");

    InOrder order = inOrder(tenantLock, quotas);
    order.verify(tenantLock).lock(TENANT);
    order.verify(quotas).findByTenantIdAndQuotaKey(TENANT, KEY);
    order.verifyNoMoreInteractions();
    verify(quotas, never()).save(any());
    verifyNoInteractions(audit);
  }

  @Test
  void limitBelowTodaysLedgerUsageIsRejectedWithoutSaveOrAudit() {
    when(quotas.findByTenantIdAndQuotaKey(TENANT, KEY)).thenReturn(Optional.empty());
    when(quotas.exportUsage(TENANT, DailyExportQuota.today())).thenReturn(900L);

    assertThatThrownBy(() -> admin.setQuota(KEY, 800, true, ACTOR))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Quota limit is below current usage");

    verify(tenantLock).lock(TENANT);
    verify(quotas, never()).save(any());
    verifyNoInteractions(audit);
  }

  @Test
  void nonExportKeysKeepUsedValueSemanticsAndNeverReadTheExportLedger() {
    TenantQuota existing = quota("members", 3);
    when(quotas.findByTenantIdAndQuotaKey(TENANT, "members")).thenReturn(Optional.of(existing));

    admin.setQuota("members", 5, true, ACTOR);

    verify(tenantLock).lock(TENANT);
    verify(quotas, never()).exportUsage(anyLong(), anyString());
    assertThat(existing.getLimitValue()).isEqualTo(5);
    assertThat(existing.getUsedValue()).isEqualTo(3);

    assertThatThrownBy(() -> admin.setQuota("members", 2, true, ACTOR))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Quota limit is below current usage");

    verify(quotas, times(1)).save(existing);
    verify(audit, times(1)).record(ACTOR, "QUOTA_UPDATED", "members", "limit=5,enforced=true");
  }

  @Test
  void createsANewRowForTheLockedTenantOnlyAfterTheLock() {
    when(quotas.findByTenantIdAndQuotaKey(TENANT, KEY)).thenReturn(Optional.empty());
    when(quotas.exportUsage(TENANT, DailyExportQuota.today())).thenReturn(0L);

    TenantQuota saved = admin.setQuota(KEY, 100, false, ACTOR);

    InOrder order = inOrder(tenantLock, quotas, audit);
    order.verify(tenantLock).lock(TENANT);
    order.verify(quotas).findByTenantIdAndQuotaKey(TENANT, KEY);
    order.verify(quotas).exportUsage(TENANT, DailyExportQuota.today());
    order.verify(quotas).save(saved);
    order.verify(audit).record(ACTOR, "QUOTA_UPDATED", KEY, "limit=100,enforced=false");
    order.verifyNoMoreInteractions();

    assertThat(saved.getTenantId()).isEqualTo(TENANT);
    assertThat(saved.getQuotaKey()).isEqualTo(KEY);
  }

  private TenantQuota quota(String key, long used) {
    TenantQuota row = new TenantQuota();
    row.setTenantId(TENANT);
    row.setQuotaKey(key);
    row.setLimitValue(used);
    row.setUsedValue(used);
    row.setEnforced(true);
    return row;
  }
}
