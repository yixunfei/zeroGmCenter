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
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:tenantBranding;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false"
})
@AutoConfigureMockMvc
class TenantBrandingMockMvcTest {
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users; @Autowired TenantRepository tenants; @Autowired TenantMemberRepository members; @Autowired TenantBrandConfigRepository brands; @Autowired ConfigRevisionRepository revisions; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;
  private long a,b;
  @BeforeEach void reset(){revisions.deleteAll();brands.deleteAll();members.deleteAll();users.deleteAll();a=tenants.findByTenantKey("default").orElseThrow().getId();Tenant x=tenants.findByTenantKey("branding-b").orElseGet(()->{Tenant t=new Tenant();t.setTenantKey("branding-b");t.setName("Brand B");return tenants.save(t);});b=x.getId();save("brand-a",a,"ADMIN");save("brand-b",b,"ADMIN");}
  @Test void tenantsHaveIndependentPublishedBrandingAndRollback() throws Exception {String ta=login("brand-a"),tb=login("brand-b");String theme="{\"schemaVersion\":1,\"displayName\":\"Tenant A\",\"primaryColor\":\"#112233\",\"secondaryColor\":\"#334455\",\"fontFamily\":\"Inter\",\"density\":\"compact\",\"loginTitle\":\"A Login\",\"loginSubtitle\":\"A Subtitle\",\"navigation\":[\"dashboard\",\"players\"]}";
    String first=mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(ta)).contentType(MediaType.APPLICATION_JSON).content(theme)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();long r1=json.readTree(first).path("data").path("revision").asLong();
    String published=mvc.perform(post("/api/admin/tenant/branding/revisions/"+r1+"/publish").header("Authorization",bearer(ta))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long publishCommand=json.readTree(published).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(publishCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    mvc.perform(get("/api/branding").header("Authorization",bearer(ta))).andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value("Tenant A"));
    mvc.perform(get("/api/branding").header("Authorization",bearer(tb))).andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value("GM Console"));
    String second=mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(ta)).contentType(MediaType.APPLICATION_JSON).content(theme.replace("Tenant A","Tenant A2"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();long r2=json.readTree(second).path("data").path("revision").asLong();
    String rolledBack=mvc.perform(post("/api/admin/tenant/branding/revisions/"+r2+"/rollback").header("Authorization",bearer(ta))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long rollbackCommand=json.readTree(rolledBack).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(rollbackCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    assertThat(revisions.findByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(a,"tenant-branding",a)).hasSize(3);
  }
  @Test void invalidThemeAndNonAdminWriteAreRejected() throws Exception {String t=login("brand-a");mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(t)).contentType(MediaType.APPLICATION_JSON).content("{\"primaryColor\":\"red\",\"fontFamily\":\"url(x)\"}" )).andExpect(status().isBadRequest());}
  @Test void invalidAssetsAndNavigationAreRejected() throws Exception {String t=login("brand-a");for(String body:List.of("{\"logoUrl\":\"javascript:alert(1)\"}","{\"logoUrl\":\"data:text/plain,x\"}","{\"navigation\":[\"unknown-route\"]}","{\"primaryColor\":\"#12345\"}")){mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(t)).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());}}
  @Test void nonAdminCannotWriteOrReleaseAndCrossTenantRevisionIsHidden() throws Exception {String admin=login("brand-a");String first=mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(admin)).contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"A\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();long revision=json.readTree(first).path("data").path("revision").asLong();String viewerName="brand-viewer";save(viewerName,a,"VIEWER");String viewer=login(viewerName);mvc.perform(put("/api/admin/tenant/branding/draft").header("Authorization",bearer(viewer)).contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"blocked\"}")).andExpect(status().isForbidden());mvc.perform(post("/api/admin/tenant/branding/revisions/"+revision+"/publish").header("Authorization",bearer(viewer))).andExpect(status().isForbidden());String other=login("brand-b");mvc.perform(get("/api/admin/tenant/branding/diff").param("from",String.valueOf(revision)).param("to",String.valueOf(revision)).header("Authorization",bearer(other))).andExpect(status().isBadRequest());}
  private void save(String n,long tenant,String role){User u=new User();u.setUsername(n);u.setTenantId(tenant);u.setPassword(encoder.encode("secret"));u.setRole(role);u.setEnabled(true);users.save(u);}
  private String login(String n)throws Exception{String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",n,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();}
  private String bearer(String t){return "Bearer "+t;}
}
