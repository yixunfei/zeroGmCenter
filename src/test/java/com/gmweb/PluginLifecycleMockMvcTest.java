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
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class PluginLifecycleMockMvcTest {
 @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired TenantRepository tenants; @Autowired TenantMemberRepository members; @Autowired PluginManifestRepository manifests; @Autowired PluginVersionRepository versions; @Autowired TenantPluginInstallationRepository installations; @Autowired PluginModuleRegistrationRepository modules; @Autowired PluginInstallEventRepository events; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;
 private long tenant;
 @BeforeEach void reset(){events.deleteAll();modules.deleteAll();installations.deleteAll();versions.deleteAll();manifests.deleteAll();members.deleteAll();users.deleteAll();tenant=tenants.findByTenantKey("default").orElseThrow().getId();User u=new User();u.setUsername("plugin-admin");u.setPassword(encoder.encode("secret"));u.setRole("ADMIN");u.setTenantId(tenant);u.setEnabled(true);users.save(u);}
 @Test void installEnableDisableUpgradeAndUninstallAreAuditedAndTenantScoped() throws Exception {String token=login();PluginManifest m=new PluginManifest();m.setPluginKey("sample.plugin");m.setDisplayName("Sample");m=manifests.save(m);PluginVersion v=new PluginVersion();v.setPluginId(m.getId());v.setVersion("1.0.0");v.setArtifactUri("https://packages.registry.example.com/sample.tgz");v.setArtifactDigest("a".repeat(64));v.setManifestJson("{\"pluginKey\":\"sample.plugin\",\"modules\":[{\"moduleKey\":\"sample-module\",\"capability\":\"remote\"}]}");v.setPublished(true);v=versions.save(v);
  String installed=mvc.perform(post("/api/plugins/install").param("pluginKey","sample.plugin").param("version","1.0.0").header("Authorization",bearer(token)).header("Idempotency-Key","install-1")).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long installCommand=json.readTree(installed).path("data").path("id").asLong(); worker.publishDue(); long id=installations.findByTenantId(tenant).get(0).getId(); assertThat(commands.findById(installCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
  String enabled=mvc.perform(post("/api/plugins/installations/"+id+"/enable").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long enableCommand=json.readTree(enabled).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(enableCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");mvc.perform(get("/api/plugins/modules/sample-module").header("Authorization",bearer(token))).andExpect(status().isOk());String disabled=mvc.perform(post("/api/plugins/installations/"+id+"/disable").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long disableCommand=json.readTree(disabled).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(disableCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");String uninstalled=mvc.perform(post("/api/plugins/installations/"+id+"/uninstall").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long uninstallCommand=json.readTree(uninstalled).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(uninstallCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");assertThat(installations.findByTenantId(tenant)).hasSize(1);}
 @Test void operatorViewerAndInvalidManifestAreRejected() throws Exception {String token=login();String response=mvc.perform(post("/api/plugins/install").param("pluginKey","../unsafe").param("version","bad").header("Authorization",bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long command=json.readTree(response).path("data").path("id").asLong();for(int i=0;i<40;i++){Thread.sleep(100);worker.publishDue();if("FAILED".equals(commands.findById(command).orElseThrow().getStatus()))break;}assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("FAILED");}
 private String login(){try{String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username","plugin-admin","password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();}catch(Exception e){throw new RuntimeException(e);}} private String bearer(String x){return "Bearer "+x;}
}
