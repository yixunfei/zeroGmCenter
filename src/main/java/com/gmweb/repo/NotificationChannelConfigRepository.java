package com.gmweb.repo;

import com.gmweb.model.NotificationChannelConfig;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface NotificationChannelConfigRepository extends JpaRepository<NotificationChannelConfig, Long> {
  List<NotificationChannelConfig> findByTenantIdOrderByIdAsc(Long tenantId);
  Optional<NotificationChannelConfig> findByTenantIdAndId(Long tenantId, Long id);
  List<NotificationChannelConfig> findByTenantIdAndChannelTypeAndEnabledTrue(Long tenantId, String channelType);
}
