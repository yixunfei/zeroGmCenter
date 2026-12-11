package com.gmweb.questions;

import com.gmweb.security.TenantContext;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Retains just the last object visibility for previously admitted exports. */
@Component
public final class QuestionLifecycle {
  private final JdbcTemplate jdbc;

  public QuestionLifecycle(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  record VisibilityAnchor(long game, long owner, String visibility, Long team) {}

  void retire(DatasetQuestion question) {
    jdbc.update("""
        insert into dataset_question_retirements
          (tenant_id,question_id,game_id,owner_id,visibility,team_id)
        values (?,?,?,?,?,?)
        """, question.getTenantId(), question.getId(), question.getGameId(), question.getOwnerId(),
        question.getVisibility(), question.getTeamId());
  }

  Optional<VisibilityAnchor> retired(long question) {
    return jdbc.query("""
        select game_id,owner_id,visibility,team_id
        from dataset_question_retirements where tenant_id=? and question_id=?
        """, (row, index) -> new VisibilityAnchor(row.getLong(1), row.getLong(2), row.getString(3),
        row.getObject(4, Long.class)), TenantContext.require(), question).stream().findFirst();
  }

  long activeSchedules(long question) {
    return jdbc.queryForObject("""
        select count(*) from dataset_schedules where tenant_id=? and question_id=? and enabled=true
        """, Long.class, TenantContext.require(), question);
  }
}
