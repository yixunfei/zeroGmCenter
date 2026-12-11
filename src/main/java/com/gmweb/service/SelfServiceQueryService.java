package com.gmweb.service;

import com.gmweb.model.QueryDefinition;
import com.gmweb.model.SavedView;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Self-service facade enforcing the same query, field, scope and export boundaries for end users. */
@Service
public class SelfServiceQueryService {
  private final QueryEngineService queries;
  private final com.gmweb.repo.QueryDefinitionRepository definitions;
  private final FieldPolicyService policies;
  private final ExportJobService exports;
  public SelfServiceQueryService(QueryEngineService queries, com.gmweb.repo.QueryDefinitionRepository definitions, FieldPolicyService policies, ExportJobService exports) { this.queries=queries;this.definitions=definitions;this.policies=policies;this.exports=exports; }
  public List<Map<String,Object>> catalog(){return queries.catalog().stream().map(item->{Map<String,Object> result=new LinkedHashMap<>(item);result.put("selfService",true);result.put("scope","tenant/game/environment/zone");result.put("exportApproval","large or sensitive results may require approval");return result;}).toList();}
  public List<QueryDefinition> definitions(){return queries.definitions().stream().filter(q->{if(!"PUBLISHED".equalsIgnoreCase(q.getStatus()))return false;try{queries.assertReadable(q);return true;}catch(Exception e){return false;}}).toList();}
  public QueryEngineService.QueryPage run(String key,Map<String,Object> request){return queries.runPublished(key,request);}
  public List<SavedView> views(String key){queries.requirePublished(key);return queries.views(key);}
  public SavedView saveView(String key,Map<String,Object> body,boolean shared,String actor){queries.requirePublished(key);return queries.saveView(key,body,shared,actor);}
  public void deleteView(long id,String actor){queries.deleteView(id,actor);}
  public com.gmweb.model.ExportJob export(String key,Map<String,Object> request,String actor){queries.requirePublished(key);QueryDefinition q=queries.definition(key);queries.assertReadable(q);if(!q.isExportAllowed())throw new IllegalArgumentException("Export is disabled for this query");return exports.request(key,request,"CSV",actor);}
}
