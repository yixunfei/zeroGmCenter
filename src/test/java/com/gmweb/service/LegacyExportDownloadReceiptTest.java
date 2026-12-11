package com.gmweb.service;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.*;
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-prepare;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
 class LegacyExportDownloadReceiptTest extends LegacyDownloadReceiptFixture {}
