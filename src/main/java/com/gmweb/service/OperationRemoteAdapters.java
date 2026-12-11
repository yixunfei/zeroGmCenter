package com.gmweb.service;

import com.gmweb.remote.RemoteHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.util.UriComponentsBuilder;

/** Business-specific gateways sharing one signed/retrying HTTP client. */
@Service
public class OperationRemoteAdapters {
  private final RemoteHttpClient http;
  private final DynamicApiExecutionService dynamic;
  private final String mailUrl, redeemUrl, announcementUrl, zoneUrl, mutationUrl;
  private final String scheduledAnnouncementUrl;
  private final String announcementReceiptUrl;
  private final String announcementWithdrawalUrl;
  @Autowired
  public OperationRemoteAdapters(RemoteHttpClient http, DynamicApiExecutionService dynamic,
      @Value("${remote.mail-url:http://localhost:18081/mail}") String mailUrl,
      @Value("${remote.redeem-url:http://localhost:18081/redeem}") String redeemUrl,
      @Value("${remote.announcement-url:http://localhost:18081/announcement}") String announcementUrl,
      @Value("${remote.zone-url:http://localhost:18081/zone}") String zoneUrl,
      @Value("${remote.mutation-url:http://localhost:18081/mutation}") String mutationUrl,
      @Value("${remote.announcement-scheduled-url:}") String scheduledAnnouncementUrl,
      @Value("${remote.announcement-receipt-url:}") String announcementReceiptUrl,
      @Value("${remote.announcement-withdrawal-url:}") String announcementWithdrawalUrl) {
    this.http=http; this.dynamic=dynamic; this.mailUrl=mailUrl; this.redeemUrl=redeemUrl; this.announcementUrl=announcementUrl; this.zoneUrl=zoneUrl; this.mutationUrl=mutationUrl;
    this.scheduledAnnouncementUrl = scheduledAnnouncementUrl;
    this.announcementReceiptUrl = announcementReceiptUrl;
    this.announcementWithdrawalUrl = announcementWithdrawalUrl;
  }
  /** Compatibility constructor retained for existing direct/unit tests. */
  public OperationRemoteAdapters(RemoteHttpClient http, String mailUrl, String redeemUrl, String announcementUrl, String zoneUrl, String mutationUrl) {
    this.http=http; this.dynamic=null; this.mailUrl=mailUrl; this.redeemUrl=redeemUrl; this.announcementUrl=announcementUrl; this.zoneUrl=zoneUrl; this.mutationUrl=mutationUrl;
    this.scheduledAnnouncementUrl = "";
    this.announcementReceiptUrl = "";
    this.announcementWithdrawalUrl = "";
  }
  public Mono<Map> mail(Map<String, ?> body, String idem) {
    if (dynamic != null) {
      var delivery = dynamic.prepareDelivery("mails", body, idem);
      if (delivery.isPresent()) return delivery.get();
    }
    return http.requestForDelivery("POST", mailUrl, Map.of("X-Idempotency-Key", idem), body, Map.class);
  }
  public Mono<Map> redeem(Map body,String idem){return post(redeemUrl,body,idem);}
  public Mono<Map> announcement(Map body,String idem){return post(announcementUrl,body,idem);}
  String scheduledAnnouncementDestination() {
    if (scheduledAnnouncementUrl.isBlank()) throw new IllegalArgumentException("尚未配置公告定时投递能力");
    return destinationFingerprint(http.controlledEndpoint(scheduledAnnouncementUrl));
  }

  String announcementReceiptDestination() {
    if (announcementReceiptUrl.isBlank()) return null;
    String endpoint = http.controlledEndpoint(announcementReceiptUrl);
    if (URI.create(endpoint).getRawQuery() != null) throw new IllegalArgumentException("公告回执查询地址需要独立路径");
    return destinationFingerprint(endpoint);
  }

  String announcementWithdrawalDestination() {
    return announcementWithdrawalUrl.isBlank() ? null : destinationFingerprint(http.controlledEndpoint(announcementWithdrawalUrl));
  }

  private static String destinationFingerprint(String endpoint) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(endpoint.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 unavailable", unavailable);
    }
  }

  Mono<Map> scheduledAnnouncement(Map<String, Object> body, String key, String destination) {
    if (!destination.equals(scheduledAnnouncementDestination()))
      throw new IllegalArgumentException("公告投递目标已变更");
    return http.requestForReceipt("POST", scheduledAnnouncementUrl, Map.of("X-Idempotency-Key", key), body, Map.class);
  }

  Mono<Map> announcementReceipt(UUID operationId, long tenantId) {
    String url = UriComponentsBuilder.fromUriString(announcementReceiptUrl).queryParam("operationId", operationId)
        .queryParam("tenantId", tenantId).build().toUriString();
    return http.requestForReceipt("GET", url, Map.of(), null, Map.class);
  }

  Mono<Map> withdrawAnnouncement(Map<String, String> body) {
    return http.requestForReceipt("POST", announcementWithdrawalUrl, Map.of("X-Idempotency-Key", body.get("operationId")),
        body, Map.class);
  }
  public Mono<Map> zone(Map body,String idem){return post(zoneUrl,body,idem);}
  public Mono<Map> mutation(Map body,String idem){return post(mutationUrl,body,idem);}
  private Mono<Map> post(String url,Map body,String idem){return http.post(url,body,Map.of("X-Idempotency-Key",idem),Map.class);}
}
