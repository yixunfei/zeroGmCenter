package com.gmweb.service;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 租户行锁：{@code select id from tenants where id=? for update}（QUOTA-GOVERNANCE 设计 R2 §5）。
 *
 * <p>锁键与 {@code DailyExportQuota.reserve/release}、{@code ExportAdmissionService} 的既有内联锁
 * 完全一致，因此管理员改额与同租户的 reserve/release/受理共用同一把数据库行锁。本切片只新增
 * {@code setQuota} 这一个消费者；既有内联副本按任务卡非目标保持原样，不在本卡合并。
 *
 * <p>{@link Propagation#MANDATORY} 让锁只能嵌入调用方已开启的事务：无事务时直接失败，避免在
 * autocommit 下取得一把立即释放、毫无串行意义的锁。锁查询失败原样传播；租户行不存在时以普通
 * {@link IllegalStateException} 失败关闭（消息不含 SQL），调用方不得继续写 quota 或审计。
 */
@Service
public class TenantRowLock {
  private static final String LOCK_SQL = "select id from tenants where id=? for update";

  private final JdbcTemplate jdbc;

  public TenantRowLock(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 在调用方事务内锁定给定租户行；必须在任何 quota 读取或写入之前调用。 */
  @Transactional(propagation = Propagation.MANDATORY)
  public void lock(long tenantId) {
    List<Long> rows = jdbc.query(LOCK_SQL, (rs, rowNum) -> rs.getLong(1), tenantId);
    if (rows.isEmpty()) throw new IllegalStateException("当前租户不存在，无法获取租户锁");
  }
}
