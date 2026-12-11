package com.gmweb.queryexecution;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.util.Objects;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.EntityKey;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.persister.entity.EntityPersister;
import org.springframework.stereotype.Component;

/**
 * 托管上下文协调（H20-CLAIM-CLEANUP-MANAGED-STATE-01，R2）。
 *
 * <p>缺陷机理（V01 源码推断，本轮真实事务反例已复现）：A5/A6 以默认 REQUIRED 参与外层 JPA
 * 事务完成 native UPDATE 后，持久化上下文中调用方已托管的 {@link DatasetJob} 仍是旧快照；
 * 调用方随后修改无关字段并 flush 时，无 @DynamicUpdate 的全列 UPDATE 把内存旧值（QUEUED/
 * failure=NULL/finished_at=NULL/旧租约）整行写回，终态丢失而终态审计保留。
 *
 * <p>方案复用已接受 DECISION-CORE 协调思想（{@code ExportApprovalDecisionService
 * .synchronizeManagedEntity}，不改该裁决链、不加 @DynamicUpdate、不 clear、不 REQUIRES_NEW、
 * 不以旧实体整行回写）：
 *
 * <ul>
 *   <li>仅持久化上下文内按键查找（{@code PersistenceContext.getEntity}，不触库、绝不
 *       find）；无托管实体零加载零回写——单独由 worker 启动的事务不受影响。</li>
 *   <li>已有托管实体：先按 Hibernate 脏检查快照（EntityEntry.loadedState）逐属性捕获调用方
 *       未提交修改，再由 A5/A6 服务在命中 1 行（行锁由本事务条件 UPDATE 持有）或 0 行返回
 *       路径（见 {@link #coordinateOnZeroRow} 的等待与失败性质）调用，执行
 *       {@code refresh(PESSIMISTIC_WRITE)} 同连接当前读，把实体整体重置为数据库当前完整
 *       字段，最后仅重放调用方未提交修改。后续 flush 因此只写出“数据库当前值 + 调用方修改”，
 *       不会回写终态前的旧快照。</li>
 *   <li>loadedState 为 null（只读/未初始化代理）或非 MANAGED 状态：flush 不会对其产生整行
 *       UPDATE，直接跳过。</li>
 *   <li>命中 1 行路径（条件 UPDATE 已持行锁）与 0 行路径（未持锁）分别由
 *       {@link #coordinateWithHeldRowLock} 与 {@link #coordinateOnZeroRow} 进入，二者共享
 *       同一捕获-当前读-重放主体，差别仅在行锁前提与等待性质（R3）。</li>
 * </ul>
 */
@Component
class ExportApprovalManagedStateCoordinator {

  @PersistenceContext private EntityManager entityManager;

  /** 前提：同一事务内已通过条件 UPDATE/锁定读持有该行；否则不得调用。 */
  void coordinateWithHeldRowLock(long jobId) {
    coordinate(jobId);
  }

  /**
   * 0 行返回路径（未持行锁）的托管实体协调（H20-CLAIM-CLEANUP-MANAGED-STATE-01，R3）。
   *
   * <p>条件更新返回 0 行时，并发胜者可能已在本事务快照之后提交终态（V02 真实 H2 反例：
   * A5 期望 CANCELLED、A6 期望 FAILED，实得 QUEUED）；若本事务已托管同一实体，后续 flush
   * 的全列 UPDATE 会把旧快照整行写回，覆盖胜者终态而胜者审计保留。因此 0 行路径对已托管
   * 同一实体也必须协调。无托管实体（worker 单行短事务等）仅做持久化上下文内按键查找，零
   * 加载、零回写、零额外 SQL。
   *
   * <p>短当前读的边界与性质：{@code refresh(PESSIMISTIC_WRITE)} 是同事务同连接的锁定当前
   * 读（MySQL RR 下同样绕过快照读到最新已提交值），锁随调用方事务持续到其提交/回滚——与
   * 调用方随后 flush 整行 UPDATE 本身要取的行锁相同，不引入新的无界等待（胜者已提交则立
   * 即可读；若另一事务在途持锁，等待上界即该事务剩余时长，调用方不协调也将在 flush 时等
   * 同一把锁）。行被并发删除时 refresh 抛 {@code EntityNotFoundException}，调用方事务整体
   * 回滚（失败闭合，无部分状态）；行未变化时 refresh 为等值重读，仅重放调用方修改。
   */
  void coordinateOnZeroRow(long jobId) {
    coordinate(jobId);
  }

  /** 捕获调用方未提交修改 → 锁定当前读整体重置 → 仅重放调用方修改。不写任何数据、不产生事件。 */
  private void coordinate(long jobId) {
    SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
    EntityPersister persister =
        session
            .getFactory()
            .getRuntimeMetamodels()
            .getMappingMetamodel()
            .getEntityDescriptor(DatasetJob.class);
    Object existing = session.getPersistenceContext().getEntity(new EntityKey(jobId, persister));
    if (!(existing instanceof DatasetJob job)) return;
    EntityEntry entry = session.getPersistenceContext().getEntry(job);
    if (entry == null || entry.getStatus() != Status.MANAGED) return;
    Object[] loaded = entry.getLoadedState();
    if (loaded == null) return;
    EntityPersister jobPersister = entry.getPersister();
    Object[] current = jobPersister.getPropertyValues(job);
    Object[] callerPending = new Object[current.length];
    boolean[] callerChanged = new boolean[current.length];
    for (int i = 0; i < current.length; i++) {
      callerChanged[i] = !Objects.equals(current[i], loaded[i]);
      callerPending[i] = current[i];
    }
    // refresh 的锁定读是同连接当前读：命中 1 行路径行锁已由条件 UPDATE 持有，无新等待；
    // 0 行路径等待性质见 {@link #coordinateOnZeroRow}。只会读到本事务未提交结果与最新已
    // 提交数据。
    entityManager.refresh(job, LockModeType.PESSIMISTIC_WRITE);
    Object[] reconciled = jobPersister.getPropertyValues(job);
    for (int i = 0; i < reconciled.length; i++)
      if (callerChanged[i]) reconciled[i] = callerPending[i];
    jobPersister.setPropertyValues(job, reconciled);
  }
}
