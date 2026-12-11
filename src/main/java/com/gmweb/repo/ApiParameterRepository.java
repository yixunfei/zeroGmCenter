package com.gmweb.repo;
import com.gmweb.model.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface ApiParameterRepository extends JpaRepository<ApiParameter,Long>{
 List<ApiParameter> findByTenantId(Long tenantId);
 List<ApiParameter> findByApiDefinitionIdOrderByIdAsc(Long apiDefinitionId);
 List<ApiParameter> findByApiDefinitionId(Long apiDefinitionId);
 List<ApiParameter> findByTenantIdAndApiDefinitionId(Long tenantId, Long apiDefinitionId);
 Optional<ApiParameter> findByTenantIdAndId(Long tenantId, Long id);
 @Query("select (count(p) > 0) from ApiParameter p where p.apiDefinitionId=:api and lower(p.name)=lower(:name) and upper(p.location)=upper(:location) and (:id is null or p.id<>:id)")
 boolean existsDuplicate(@Param("api") Long apiDefinitionId,@Param("name") String name,@Param("location") String location,@Param("id") Long id);
}
