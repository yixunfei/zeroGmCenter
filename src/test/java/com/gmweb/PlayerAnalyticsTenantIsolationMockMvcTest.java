package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class PlayerAnalyticsTenantIsolationMockMvcTest {
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users; @Autowired TenantRepository tenants; @Autowired TenantMemberRepository members;
  @Autowired PlayerRepository players; @Autowired PlayerEventRepository events; @Autowired PaymentTransactionRepository payments; @Autowired FunnelEventRepository funnels;
  @Autowired RoleRepository roles; @Autowired ResourceScopeRepository scopes; @Autowired MemberRoleAssignmentRepository assignments;
  private Long tenantA, tenantB;

  @BeforeEach void reset() {
    funnels.deleteAll(); payments.deleteAll(); events.deleteAll(); players.deleteAll(); members.deleteAll(); users.deleteAll();
    tenantA=tenants.findByTenantKey("default").orElseThrow().getId();
    Tenant b=tenants.findByTenantKey("tenant-b").orElseGet(() -> { Tenant created=new Tenant(); created.setTenantKey("tenant-b"); created.setName("Tenant B"); return tenants.save(created); });
    tenantB=b.getId();
    seedUser("alice", tenantA, "ADMIN"); seedUser("bob", tenantB, "ADMIN");
    seedPlayer(tenantA,"player-a","Alice"); seedPlayer(tenantB,"player-b","Bob");
    LocalDateTime now=LocalDateTime.now().minusDays(2);
    seedEvent(tenantA,"player-a","login",now); seedEvent(tenantB,"player-b","login",now);
    seedPayment(tenantA,"tx-a","player-a",new BigDecimal("10.00"),now); seedPayment(tenantB,"tx-b","player-b",new BigDecimal("90.00"),now);
    seedFunnel(tenantA,"player-a","checkout","start",1,now); seedFunnel(tenantB,"player-b","checkout","start",1,now);
  }
  @Test void playerListAndIdAndPatchAreTenantScoped() throws Exception {
    String a=login("alice"), b=login("bob");
    mvc.perform(get("/api/players").header("Authorization",bearer(a))).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1)).andExpect(jsonPath("$.data.items[0].nickname").value("Alice"));
    long bId=players.findByTenantIdAndAccountId(tenantB,"player-b").orElseThrow().getId();
    mvc.perform(get("/api/players/"+bId).header("Authorization",bearer(a))).andExpect(status().isBadRequest());
    mvc.perform(patch("/api/players/"+bId).header("Authorization",bearer(a)).contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"BANNED\",\"level\":99,\"gold\":999}" )).andExpect(status().isBadRequest());
    assertThat(players.findById(bId).orElseThrow().getStatus()).isEqualTo("ACTIVE");
    mvc.perform(get("/api/players").header("Authorization",bearer(b))).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
  }
  @Test void analyticsStatisticsAndWritesAreTenantScoped() throws Exception {
    String a=login("alice"), b=login("bob");
    mvc.perform(get("/api/analytics/revenue").header("Authorization",bearer(a))).andExpect(status().isOk()).andExpect(jsonPath("$.data.revenue").value(10.0));
    mvc.perform(get("/api/analytics/revenue").header("Authorization",bearer(b))).andExpect(status().isOk()).andExpect(jsonPath("$.data.revenue").value(90.0));
    mvc.perform(post("/api/analytics/payments").header("Authorization",bearer(a)).contentType(MediaType.APPLICATION_JSON).content("{\"transactionId\":\"tx-new\",\"playerId\":\"player-a\",\"amount\":\"5.00\",\"status\":\"SUCCESS\",\"transactionTime\":\""+LocalDateTime.now()+"\"}" )).andExpect(status().isOk());
    mvc.perform(post("/api/analytics/payments").header("Authorization",bearer(a)).contentType(MediaType.APPLICATION_JSON).content("{\"transactionId\":\"tx-cross\",\"playerId\":\"not-a-player-of-a\",\"amount\":\"5.00\",\"status\":\"SUCCESS\",\"transactionTime\":\""+LocalDateTime.now()+"\"}" )).andExpect(status().isBadRequest());
    mvc.perform(get("/api/analytics/revenue").header("Authorization",bearer(b))).andExpect(status().isOk()).andExpect(jsonPath("$.data.revenue").value(90.0));
  }

  @Test void searchAndPlayerHistoryHonorTenantAndPaymentPermissions() throws Exception {
    String admin = bearer(login("alice"));
    long id = players.findByTenantIdAndAccountId(tenantA, "player-a").orElseThrow().getId();
    mvc.perform(get("/api/players").param("search", "lIc").header("Authorization", admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].id").value((int) id))
        .andExpect(jsonPath("$.data.items[0].accountId").value("pl****-a"));
    mvc.perform(get("/api/players").param("search", "player-a").header("Authorization", admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
    for (String search : List.of("player-b", "%", "_")) {
      mvc.perform(get("/api/players").param("search", search).header("Authorization", admin))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
    }

    LocalDateTime now = LocalDateTime.now();
    seedEvent(tenantB, "player-a", "foreign-event", now);
    seedPayment(tenantB, "tx-foreign-account", "player-a", new BigDecimal("100.00"), now);
    mvc.perform(get("/api/players/{id}/activity", id).header("Authorization", admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].name").value("login")).andExpect(jsonPath("$.data.items[0].playerId").doesNotExist());
    mvc.perform(get("/api/players/{id}/orders", id).header("Authorization", admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].transactionId").value("tx-a"))
        .andExpect(jsonPath("$.data.items[0].amount").value("10.0000"));

    seedUser("reader", tenantA, "VIEWER");
    String viewer = bearer(login("reader"));
    mvc.perform(get("/api/players/{id}/activity", id).header("Authorization", viewer)).andExpect(status().isOk());
    mvc.perform(get("/api/players/{id}/orders", id).header("Authorization", viewer)).andExpect(status().isForbidden());
  }

  @Test void gameAssignmentDoesNotGrantAccessToTenantPlayerRecords() throws Exception {
    User user = users.findByUsernameAndTenantId("alice", tenantA).orElseThrow();
    TenantMember member = new TenantMember();
    member.setTenantId(tenantA); member.setUserId(user.getId()); member.setRole("ADMIN");
    member = members.save(member);
    ResourceScope scope = scopes.findByTenantIdAndScopeTypeAndScopeKeyAndEnabledTrue(tenantA, "GAME", "directory-game")
        .orElseGet(() -> {
          ResourceScope created = new ResourceScope();
          created.setTenantId(tenantA); created.setScopeType("GAME"); created.setScopeKey("directory-game");
          return scopes.save(created);
        });
    MemberRoleAssignment assignment = new MemberRoleAssignment();
    assignment.setTenantMemberId(member.getId()); assignment.setScopeId(scope.getId());
    assignment.setRoleId(roles.findByRoleKeyAndTenantIdIsNull("ADMIN").orElseThrow().getId());
    assignments.save(assignment);
    String token = bearer(login("alice"));
    long id = players.findByTenantIdAndAccountId(tenantA, "player-a").orElseThrow().getId();
    mvc.perform(get("/api/players").header("Authorization", token)).andExpect(status().isForbidden());
    mvc.perform(get("/api/players/{id}/orders", id).header("Authorization", token)).andExpect(status().isForbidden());
  }

  @Test void historySliceUsesIdToBreakTimestampTiesAndPreservesNullableFields() throws Exception {
    long id = players.findByTenantIdAndAccountId(tenantA, "player-a").orElseThrow().getId();
    var time = LocalDateTime.of(2099, 3, 8, 7, 0);
    for (int i = 0; i < 21; i++) {
      seedEvent(tenantA, "player-a", "event-" + i, time);
      seedPayment(tenantA, "tx-page-" + i, "player-a", new BigDecimal("123456789012345.6789"), time);
    }
    String token = bearer(login("alice"));
    mvc.perform(get("/api/players/{id}/activity", id).header("Authorization", token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.hasMore").value(true))
        .andExpect(jsonPath("$.data.items.length()").value(20))
        .andExpect(jsonPath("$.data.items[0].name").value("event-20"))
        .andExpect(jsonPath("$.data.items[0].channel").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$.data.items[19].name").value("event-1"));
    mvc.perform(get("/api/players/{id}/orders", id).header("Authorization", token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.hasMore").value(true))
        .andExpect(jsonPath("$.data.items[0].transactionId").value("tx-page-20"))
        .andExpect(jsonPath("$.data.items[0].amount").value("123456789012345.6789"));
    mvc.perform(get("/api/players/{id}/orders", id).param("page", "1").header("Authorization", token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.hasMore").value(false))
        .andExpect(jsonPath("$.data.items[0].transactionId").value("tx-page-0"));
  }
  private void seedUser(String name,long tenant,String role){User u=new User();u.setUsername(name);u.setTenantId(tenant);u.setPassword(encoder.encode("secret"));u.setRole(role);users.save(u);}
  private void seedPlayer(long tenant,String account,String nick){Player p=new Player();p.setTenantId(tenant);p.setAccountId(account);p.setNickname(nick);players.save(p);}
  private void seedEvent(long tenant,String player,String name,LocalDateTime time){PlayerEvent e=new PlayerEvent();e.setTenantId(tenant);e.setPlayerId(player);e.setEventName(name);e.setEventTime(time);events.save(e);}
  private void seedPayment(long tenant,String tx,String player,BigDecimal amount,LocalDateTime time){PaymentTransaction p=new PaymentTransaction();p.setTenantId(tenant);p.setTransactionId(tx);p.setPlayerId(player);p.setAmount(amount);p.setStatus("SUCCESS");p.setTransactionTime(time);payments.save(p);}
  private void seedFunnel(long tenant,String player,String funnel,String step,int order,LocalDateTime time){FunnelEvent e=new FunnelEvent();e.setTenantId(tenant);e.setPlayerId(player);e.setFunnelName(funnel);e.setStepName(step);e.setStepOrder(order);e.setEventTime(time);funnels.save(e);}
  private String login(String name) throws Exception {String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",name,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();}
  private String bearer(String token){return "Bearer "+token;}
}
