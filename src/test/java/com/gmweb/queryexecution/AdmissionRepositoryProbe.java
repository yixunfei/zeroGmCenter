package com.gmweb.queryexecution;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 受理事务证据测试的有限查锚/写入探针（H20-ADMISSION-WIRING-TX-EVIDENCE-01）。
 *
 * <p>边界声明——夹具与真实数据库各自证明什么：
 * <ul>
 *   <li><b>夹具只控制"读"的返回与"写"后的同事务注入点</b>：
 *       MISS_ANCHOR_LOOKUPS 使接下来 N 次 findByTenantIdAndOwnerAndRequestKey 返回空，
 *       模拟 REPEATABLE READ 旧视图先于租户锁形成而漏读已提交锚（R5 §7.2 交错的确定性
 *       单线程等价——锚行真实存在且已提交，本事务"看不到"）；VIOLATE_CHECK_AFTER_SAVE
 *       只决定在真实 saveAndFlush 落行后的同一事务内执行一条真实违反 CHECK 约束的
 *       UPDATE 的时机。均不是手抛异常冒充数据库行为。</li>
 *   <li><b>真实数据库证明</b>：代理对其余一切方法（含 saveAndFlush 的真实 INSERT、
 *       计数、重叠查询）均透明委托原始 Spring Data 仓库执行——唯一键 uq_
 *       dataset_job_request 的违规、事务回滚、新事务重查、CHECK 约束违反全部由真实
 *       数据库执行并抛出真实异常。SAVE_CALLS 记录真实 saveAndFlush 执行次数（证明无锚
 *       最多一次重试）。</li>
 * </ul>
 */
final class AdmissionRepositoryProbe {

  /** 接下来 N 次查锚（findByTenantIdAndOwnerAndRequestKey）返回空（模拟RR旧视图持续漏读）。 */
  static final AtomicInteger MISS_ANCHOR_LOOKUPS = new AtomicInteger();

  /** saveAndFlush 真实执行次数（受理插入的真实发生数，用于证明重试上界）。 */
  static final AtomicInteger SAVE_CALLS = new AtomicInteger();

  /** 下一次真实 saveAndFlush 落行后，在同一事务内执行真实 CHECK 违反 UPDATE（一次性）。 */
  static volatile boolean VIOLATE_CHECK_AFTER_SAVE = false;

  private AdmissionRepositoryProbe() {}

  @TestConfiguration
  static class Configuration {

    @Bean
    @Primary
    static DatasetJobRepository admissionProbingDatasetJobRepository(
        @Qualifier("datasetJobRepository") DatasetJobRepository real, JdbcTemplate jdbcTemplate) {
      return (DatasetJobRepository)
          Proxy.newProxyInstance(
              DatasetJobRepository.class.getClassLoader(),
              new Class<?>[] {DatasetJobRepository.class},
              (proxy, method, args) -> {
                if ("findByTenantIdAndOwnerAndRequestKey".equals(method.getName())
                    && MISS_ANCHOR_LOOKUPS.getAndUpdate(current -> current > 0 ? current - 1 : 0) > 0) {
                  return Optional.empty();
                }
                // 真实执行计数发生在调用之前：唯一键冲突的 saveAndFlush 以异常结束，
                // 但仍是真实执行（用于证明重试上界）。
                boolean isSaveAndFlush = "saveAndFlush".equals(method.getName());
                if (isSaveAndFlush) {
                  SAVE_CALLS.incrementAndGet();
                }
                Object result;
                try {
                  result = method.invoke(real, args);
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
                if (isSaveAndFlush && VIOLATE_CHECK_AFTER_SAVE) {
                  VIOLATE_CHECK_AFTER_SAVE = false;
                  // 同一事务内的真实 CHECK 约束违反（夹具只控制时机，数据库真实执行）。
                  jdbcTemplate.update(
                      "UPDATE dataset_execution_jobs SET approval_state='BOGUS' WHERE id=?",
                      ((DatasetJob) result).getId());
                }
                return result;
              });
    }
  }
}
