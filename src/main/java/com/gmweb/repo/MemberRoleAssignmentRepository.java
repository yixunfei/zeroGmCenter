package com.gmweb.repo;
import com.gmweb.model.MemberRoleAssignment; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface MemberRoleAssignmentRepository extends JpaRepository<MemberRoleAssignment,Long>{ List<MemberRoleAssignment> findByTenantMemberIdAndEnabledTrue(Long memberId); }
