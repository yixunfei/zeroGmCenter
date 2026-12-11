package com.gmweb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

@Service
public class TenantBrandingService {
  private static final String KIND="tenant-branding";
  private final TenantBrandConfigRepository configs; private final ConfigRevisionRepository revisions; private final ThemeTokenValidator validator; private final ObjectMapper mapper; private final AuditService audit;
  public TenantBrandingService(TenantBrandConfigRepository c,ConfigRevisionRepository r,ThemeTokenValidator v,ObjectMapper m,AuditService a){configs=c;revisions=r;validator=v;mapper=m;audit=a;}
  private long tenant(){return TenantContext.require();}
  private TenantBrandConfig config(){return configs.findByTenantId(tenant()).orElseGet(()->{TenantBrandConfig c=new TenantBrandConfig();c.setTenantId(tenant());return configs.save(c);});}
  private Map<String,Object> defaults(){return new LinkedHashMap<>(Map.of("schemaVersion",1,"displayName","GM Console","primaryColor","#5274F6","secondaryColor","#152344","fontFamily","system","density","comfortable","loginTitle","欢迎回来","loginSubtitle","运营管理平台","navigation",ThemeTokenValidator.NAVIGATION));}
  public Map<String,Object> published(){TenantBrandConfig c=config();if(c.getCurrentRevision()==null)return defaults();ConfigRevision r=revisions.findByTenantIdAndResourceKindAndResourceIdAndRevision(tenant(),KIND,tenant(),c.getCurrentRevision()).orElseThrow(()->new IllegalStateException("Published branding revision missing"));return parse(r.getSnapshotJson());}
  public List<ConfigRevision> history(){return revisions.findByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(tenant(),KIND,tenant());}
  public Map<String,Object> draft(){List<ConfigRevision> h=history();return h.stream().filter(r->"DRAFT".equals(r.getStage())).findFirst().map(r->parse(r.getSnapshotJson())).orElse(defaults());}
  @Transactional public ConfigRevision saveDraft(Map<String,Object> theme,String actor,Long baseRevision){validator.validate(theme);TenantBrandConfig c=config();long current=history().stream().mapToLong(ConfigRevision::getRevision).max().orElse(0);if(baseRevision!=null&&baseRevision!=current)throw new com.gmweb.web.OperationConflictException("Branding revision conflict");ConfigRevision r=new ConfigRevision();r.setTenantId(tenant());r.setResourceKind(KIND);r.setResourceId(tenant());r.setRevision(current+1);String json=write(theme);r.setSnapshotJson(json);r.setContentHash(hash(json));r.setStage("DRAFT");r.setCreatedBy(actor);ConfigRevision saved=revisions.save(r);audit.record(actor,"BRANDING_DRAFT_SAVED",String.valueOf(tenant()),"revision="+saved.getRevision());return saved;}
  @Transactional public ConfigRevision publish(long revision,String actor){ConfigRevision r=find(revision);validator.validate(parse(r.getSnapshotJson()));r.setStage("PUBLISHED");r.setPublishedBy(actor);r.setPublishedAt(Instant.now());ConfigRevision saved=revisions.save(r);TenantBrandConfig c=config();c.setCurrentRevision(saved.getRevision());c.setUpdatedBy(actor);c.setUpdatedAt(Instant.now());configs.save(c);audit.record(actor,"BRANDING_PUBLISHED",String.valueOf(tenant()),"revision="+revision);return saved;}
  @Transactional public ConfigRevision rollback(long revision,String actor){ConfigRevision target=find(revision);return saveDraft(parse(target.getSnapshotJson()),actor,null);}
  public Map<String,Object> diff(long from,long to){ConfigRevision a=find(from),b=find(to);Map<String,Object>x=parse(a.getSnapshotJson()),y=parse(b.getSnapshotJson());Map<String,Object> out=new LinkedHashMap<>();Set<String> keys=new TreeSet<>();keys.addAll(x.keySet());keys.addAll(y.keySet());for(String k:keys)if(!Objects.equals(x.get(k),y.get(k)))out.put(k,Map.of("from",x.get(k),"to",y.get(k)));return Map.of("fromRevision",from,"toRevision",to,"changes",out);}
  private ConfigRevision find(long n){return revisions.findByTenantIdAndResourceKindAndResourceIdAndRevision(tenant(),KIND,tenant(),n).orElseThrow(()->new IllegalArgumentException("Branding revision not found"));}
  private Map<String,Object> parse(String s){try{return mapper.readValue(s,new TypeReference<Map<String,Object>>(){});}catch(Exception e){throw new IllegalStateException("Invalid branding snapshot");}}
  private String write(Object x){try{return mapper.writeValueAsString(x);}catch(Exception e){throw new IllegalArgumentException("Invalid branding");}}
  private String hash(String x){try{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(x.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
