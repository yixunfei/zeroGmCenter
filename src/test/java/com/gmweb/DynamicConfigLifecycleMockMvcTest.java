package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class DynamicConfigLifecycleMockMvcTest {
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users; @Autowired ConfigRevisionRepository revisions; @Autowired PageDefinitionRepository pages; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;
  @BeforeEach void reset(){revisions.deleteAll();pages.deleteAll();users.deleteAll();User u=new User();u.setUsername("admin");u.setPassword(encoder.encode("secret"));u.setRole("ADMIN");u.setEnabled(true);users.save(u);}
  @Test void pageRevisionsDiffRollbackAndCanaryAreTenantScoped() throws Exception {
    String token=login();
    long id=create(token,"{\"version\":1,\"components\":[{\"id\":\"a\",\"type\":\"text\",\"content\":\"one\"}]}");
    mvc.perform(put("/api/admin/config/page-definitions/"+id).header("Authorization",bearer(token)).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"page\",\"pageKey\":\"p\",\"moduleKey\":\"m\",\"route\":\"/p\",\"configJson\":\"{\\\"version\\\":1,\\\"components\\\":[{\\\"id\\\":\\\"a\\\",\\\"type\\\":\\\"text\\\",\\\"content\\\":\\\"two\\\"}]}\"}" )).andExpect(status().isOk());
    String history=mvc.perform(get("/api/admin/config/page-definitions/"+id+"/revisions").header("Authorization",bearer(token))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(json.readTree(history).path("data").size()).isEqualTo(2);
    mvc.perform(get("/api/admin/config/page-definitions/"+id+"/diff").param("from","1").param("to","2").header("Authorization",bearer(token))).andExpect(status().isOk()).andExpect(jsonPath("$.data.changes").isNotEmpty());
    String canary=mvc.perform(post("/api/admin/config/page-definitions/"+id+"/canary").param("revision","2").param("percent","25").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long canaryCommand=json.readTree(canary).path("data").path("id").asLong(); worker.publishDue(); assertThat(commands.findById(canaryCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    String rollback=mvc.perform(post("/api/admin/config/page-definitions/"+id+"/rollback/1").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long rollbackCommand=json.readTree(rollback).path("data").path("id").asLong(); worker.publishDue(); assertThat(commands.findById(rollbackCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    assertThat(revisions.findByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(1L,"page-definitions",id)).hasSize(3);
  }
  @Test void invalidCanaryAndUnknownRevisionAreRejected() throws Exception {String token=login();long id=create(token,"{\"version\":1,\"components\":[{\"id\":\"a\",\"type\":\"text\"}]}");String response=mvc.perform(post("/api/admin/config/page-definitions/"+id+"/canary").param("revision","999").param("percent","101").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long command=json.readTree(response).path("data").path("id").asLong();for(int i=0;i<40;i++){Thread.sleep(100);worker.publishDue();if("FAILED".equals(commands.findById(command).orElseThrow().getStatus()))break;}assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("FAILED");}
  private long create(String token,String config) throws Exception {String body="{\"name\":\"page\",\"pageKey\":\"p\",\"moduleKey\":\"m\",\"route\":\"/p\",\"configJson\":"+json.writeValueAsString(config)+"}";String out=mvc.perform(post("/api/admin/config/page-definitions").header("Authorization",bearer(token)).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("id").asLong();}
  private String login() throws Exception {String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\"secret\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();}
  private String bearer(String token){return "Bearer "+token;}
}
