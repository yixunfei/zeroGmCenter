package com.gmweb.questions;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.*;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class QuestionAccess {
  // Both directory queries use d for the saved object. Apply sharing eligibility before their LIMIT.
  static final String DIRECTORY_SHARING = """
      and (d.ownerId = :userId or :administrator = true or d.visibility = 'PROJECT'
           or (d.visibility = 'TEAM'
               and exists (select m.id from TeamMember m
                            where m.tenantId = :tenant and m.teamId = d.teamId
                              and m.userId = :userId and m.enabled = true)
               and exists (select t.id from Team t
                            where t.tenantId = :tenant and t.id = d.teamId and t.enabled = true
                              and (t.gameId = d.gameId or t.gameId is null))))
      """;
  private final UserRepository users;
  private final TeamRepository teams;
  private final TeamMemberRepository members;
  private final AuthorizationService permissions;
  private final DatasetAuthorization datasets;
  private final DatasetFieldAccess fields;
  public QuestionAccess(UserRepository users, TeamRepository teams, TeamMemberRepository members,
      AuthorizationService permissions, DatasetAuthorization datasets, DatasetFieldAccess fields) {
    this.users = users; this.teams = teams; this.members = members;
    this.permissions = permissions; this.datasets = datasets; this.fields = fields;
  }
  public User user() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    permissions.require(authentication, "query:read");
    return users.findByUsernameAndTenantId(authentication.getName(), TenantContext.require()).filter(User::isEnabled)
        .orElseThrow(() -> new AccessDeniedException("账号不可用"));
  }
  public void requireReadable(DatasetQuestion question, PreviewRequest request) {
    requireQuestionVisible(question);
    requireDefinitionReadable(question, request);
  }
  void requireQuestionVisible(DatasetQuestion question) {
    requireVisible(question.getOwnerId(), question.getVisibility(), question.getTeamId(), question.getGameId(), "没有访问此查询的权限");
  }
  void requireQuestionVisible(QuestionLifecycle.VisibilityAnchor anchor) {
    requireVisible(anchor.owner(), anchor.visibility(), anchor.team(), anchor.game(), "没有访问此查询的权限");
  }
  void requireDefinitionReadable(DatasetQuestion question, PreviewRequest request) {
    datasets.require(question.getDatasetId(), request.context());
    fields.require(question.getDatasetId(), request);
  }
  /** Board-level visibility: owner, platform admin, project-wide, or an active team member of the same game. */
  public void requireBoardReadable(Dashboard board) {
    requireVisible(board.getOwnerId(), board.getVisibility(), board.getTeamId(), board.getGameId(), "没有访问此看板的权限");
  }

  /**
   * Filter parameters that mirror {@link #requireBoardReadable}. Directory listing pushes these
   * into the repository query so authorization happens before paging: pages and {@code hasMore}
   * then count only readable boards, and invisible boards cannot leak through either channel.
   */
  public record DirectoryViewer(long userId, boolean administrator) {}
  public DirectoryViewer directoryViewer() {
    User user = user();
    return new DirectoryViewer(user.getId(), administrator(user));
  }
  public boolean boardEditable(Dashboard board) {
    User user = user();
    return permissions.has(SecurityContextHolder.getContext().getAuthentication(), "query:manage")
        && (Objects.equals(board.getOwnerId(), user.getId()) || administrator(user));
  }
  public void requireBoardEditable(Dashboard board) {
    if (!boardEditable(board)) throw new AccessDeniedException("只能修改自己的看板，或由平台管理员管理");
  }
  private void requireVisible(long ownerId, String visibility, Long teamId, long game, String message) {
    User user = user();
    boolean visible = Objects.equals(ownerId, user.getId()) || administrator(user)
        || "PROJECT".equals(visibility)
        || ("TEAM".equals(visibility) && teamMember(teamId, game, user));
    if (!visible) throw new AccessDeniedException(message);
  }
  public boolean editable(DatasetQuestion question) {
    User user = user();
    return permissions.has(SecurityContextHolder.getContext().getAuthentication(), "query:manage")
        && (Objects.equals(question.getOwnerId(), user.getId()) || administrator(user));
  }
  public void requireEditable(DatasetQuestion question) {
    if (!editable(question)) throw new AccessDeniedException("只能修改自己的查询，或由平台管理员管理");
  }
  public void requireManage() {
    user(); permissions.require(SecurityContextHolder.getContext().getAuthentication(), "query:manage");
  }
  public void validateSharing(QuestionContract.Visibility visibility, Long teamId, long game) {
    if (visibility != QuestionContract.Visibility.TEAM) {
      if (teamId != null) throw new IllegalArgumentException("仅团队共享可指定团队");
      return;
    }
    User user = user();
    Team team = team(teamId, game).orElseThrow(() -> new IllegalArgumentException("目标团队不可用或属于其他游戏"));
    if (!administrator(user) && !teamMember(team.getId(), game, user))
      throw new AccessDeniedException("只能向自己所属的团队共享查询");
  }
  public List<QuestionContract.TeamOption> availableTeams(long game) {
    User user = user();
    return teams.findByTenantIdOrderByIdAsc(TenantContext.require()).stream()
        .filter(team -> team.isEnabled() && (team.getGameId() == null || team.getGameId() == game))
        .filter(team -> administrator(user) || teamMember(team.getId(), game, user))
        .map(team -> new QuestionContract.TeamOption(team.getId(), team.getName())).toList();
  }
  public String ownerName(long id) {
    return users.findById(id).filter(user -> Objects.equals(user.getTenantId(), TenantContext.require()))
        .map(User::getUsername).orElse("已停用用户");
  }
  private boolean administrator(User user) {
    return "ADMIN".equals(user.getRole()) && permissions.has(SecurityContextHolder.getContext().getAuthentication(), "query:manage");
  }
  private Optional<Team> team(Long id, long game) {
    return id == null ? Optional.empty() : teams.findByTenantIdAndId(TenantContext.require(), id)
        .filter(team -> team.isEnabled() && (team.getGameId() == null || team.getGameId() == game));
  }
  private boolean teamMember(Long id, long game, User user) {
    return team(id, game).isPresent() && members.findByTenantIdAndTeamIdAndUserId(TenantContext.require(), id, user.getId())
        .filter(TeamMember::isEnabled).isPresent();
  }
}
