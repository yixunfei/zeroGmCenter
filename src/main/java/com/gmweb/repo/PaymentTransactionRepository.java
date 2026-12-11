package com.gmweb.repo;
import com.gmweb.model.PaymentTransaction;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction,Long> {
  Optional<PaymentTransaction> findByTenantIdAndTransactionId(Long tenantId, String transactionId);
  Optional<PaymentTransaction> findByTenantIdAndId(Long tenantId, Long id);
  List<PaymentTransaction> findByTenantIdAndTransactionTimeBetween(Long tenantId, LocalDateTime from, LocalDateTime to);
  Slice<HistoryRow> findByTenantIdAndPlayerIdOrderByTransactionTimeDescIdDesc(Long tenantId, String playerId, Pageable page);

  record HistoryRow(String transactionId, BigDecimal amount, String currency, String status, LocalDateTime transactionTime) {}
}
