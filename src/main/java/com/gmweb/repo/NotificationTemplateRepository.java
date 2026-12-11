package com.gmweb.repo;

import com.gmweb.model.NotificationTemplate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface NotificationTemplateRepository extends JpaRepository<NotificationTemplate, Long> {
  List<NotificationTemplate> findByTenantIdOrderByTemplateKeyAsc(Long tenantId);
  Optional<NotificationTemplate> findByTenantIdAndTemplateKeyAndChannelTypeAndLocale(Long tenantId, String templateKey,
      String channelType, String locale);
}
