package com.gmweb.service;

import com.gmweb.remote.RemoteHttpClient;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class OperationsRemoteH2IntegrationTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); }
  @Autowired com.gmweb.repo.MailRepository mails;
  @Autowired com.gmweb.repo.AnnouncementRepository announcements;
  @Autowired com.gmweb.repo.RedeemCodeRepository codes;
  @Autowired com.gmweb.repo.ZoneRepository zones;
  @Autowired AuditService audit;

  private MockWebServer mail, redeem, announcement, zone, mutation;
  @BeforeEach void clean() throws Exception { mails.deleteAll(); announcements.deleteAll(); codes.deleteAll(); zones.deleteAll(); audit.all().forEach(x -> {}); mail=new MockWebServer();redeem=new MockWebServer();announcement=new MockWebServer();zone=new MockWebServer();mutation=new MockWebServer(); for(var s:List.of(mail,redeem,announcement,zone,mutation)){s.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));s.start();} }
  @AfterEach void close() throws Exception {for(var s:List.of(mail,redeem,announcement,zone,mutation))s.shutdown();}
  @Test void eachOperationCallsItsEndpointAndPersistsAndAudits() throws Exception {
    var http=new RemoteHttpClient(WebClient.builder(),0,1,5000,"test-signing-secret",true);
    var adapters=new OperationRemoteAdapters(http,url(mail),url(redeem),url(announcement),url(zone),url(mutation));
    var service=new OperationsService(mails,announcements,codes,zones,audit,adapters);
    service.create("mails",Map.of("title","m"),"id-mail","tester"); service.create("redeem-codes",Map.of("code","C"),"id-code","tester"); service.create("announcements",Map.of("title","a","content","c"),"id-ann","tester"); service.create("regions",Map.of("name","z"),"id-zone","tester"); service.mutate(Map.of("mutationType","SET_PLAYER_STATUS","reason","test","targetPlayerIds",List.of(1),"payload",Map.of("status","ACTIVE"),"confirm",true),"id-mut","tester");
    for(var s:List.of(mail,redeem,announcement,zone,mutation)){var r=s.takeRequest();assertThat(r.getMethod()).isEqualTo("POST");assertThat(r.getHeader("X-Signature")).isNotBlank();assertThat(r.getHeader("X-Idempotency-Key")).isNotBlank();}
    assertThat(mails.count()).isEqualTo(1);assertThat(codes.count()).isEqualTo(1);assertThat(announcements.count()).isEqualTo(1);assertThat(zones.count()).isEqualTo(1);assertThat(audit.count()).isGreaterThanOrEqualTo(5);
  }
  private String url(MockWebServer s){return s.url("/op").toString();}
}
