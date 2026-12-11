package com.gmweb.service;

import com.gmweb.model.PageAsset;
import com.gmweb.model.PageAssetRevision;
import com.gmweb.model.PageDefinition;
import com.gmweb.model.Team;
import com.gmweb.model.User;
import com.gmweb.repo.PageAssetRepository;
import com.gmweb.repo.PageAssetRevisionRepository;
import com.gmweb.repo.TeamMemberRepository;
import com.gmweb.repo.TeamRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

/** Saves reusable editor content as append-only versions. Published pages carry their own copy. */
@Service
public class PageAssetService {
  private final PageAssetRepository assets;
  private final PageAssetRevisionRepository revisions;
  private final UserRepository users;
  private final TeamRepository teams;
  private final TeamMemberRepository members;
  private final PageSchemaValidator schema;
  private final PageAssetImpact impact;
  private final AuditService audit;

  public PageAssetService(PageAssetRepository assets, PageAssetRevisionRepository revisions, UserRepository users,
      TeamRepository teams, TeamMemberRepository members, PageSchemaValidator schema, PageAssetImpact impact, AuditService audit) {
    this.assets = assets;
    this.revisions = revisions;
    this.users = users;
    this.teams = teams;
    this.members = members;
    this.schema = schema;
    this.impact = impact;
    this.audit = audit;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Catalog list(String actor, String search, int page) {
    if (search.length() > 150 || page < 0 || page > 1000) throw new IllegalArgumentException("模板查询参数无效");
    User user = user(actor);
    var accessible = availableTeams(user);
    List<Long> shared = accessible.isEmpty() ? List.of(0L) : accessible.stream().map(TeamOption::id).toList();
    var result = assets.catalog(user.getTenantId(), user.getId(), shared, search.strip(), PageRequest.of(page, 30));
    return new Catalog(result.getContent().stream().map(asset -> summary(asset, user)).toList(), accessible, result.hasNext());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Revision> history(long id, String actor) {
    PageAsset asset = readable(id, user(actor));
    return revisions.findByAssetIdOrderByRevisionDesc(asset.getId(), PageRequest.of(0, 100)).stream()
        .map(row -> new Revision(row.getRevision(), row.getCreatedAt(), row.getCreatedBy())).toList();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Content content(long id, long version, String actor) {
    User user = user(actor);
    PageAsset asset = readable(id, user);
    PageAssetRevision snapshot = revisions.findByAssetIdAndRevision(id, version)
        .orElseThrow(() -> new IllegalArgumentException("模板版本不存在"));
    return new Content(summary(asset, user), version, snapshot.getConfigJson());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public PageAssetImpact.Result impact(long id, long after, String actor) {
    if (after < 0) throw new IllegalArgumentException("页面引用游标无效");
    User user = user(actor);
    readable(id, user);
    return impact.read(user.getTenantId(), id, after);
  }

  @Transactional
  public Summary save(Long id, Form form, String actor) {
    User user = user(actor);
    PageAsset asset = id == null ? new PageAsset() : assets.lock(user.getTenantId(), id)
        .orElseThrow(() -> new IllegalArgumentException("模板不存在"));
    if (id != null) {
      if (asset.getOwnerId() != user.getId()) throw new AccessDeniedException("只能修改自己创建的模板");
      if (!Objects.equals(form.revision(), asset.getRevision())) throw new OperationConflictException("模板已更新，请重新读取");
      if (asset.getKind() != form.kind()) throw new IllegalArgumentException("模板类型不能修改");
    }
    if (form.teamId() != null && availableTeams(user).stream().noneMatch(team -> team.id() == form.teamId()))
      throw new AccessDeniedException("只能共享给自己所属的启用团队");
    PageDefinition definition = new PageDefinition();
    definition.setConfigJson(form.configJson());
    var config = schema.parseAndValidate(definition);
    PageAssetInputs.validate(config);
    if (form.kind() == PageAsset.Kind.COMPONENT && config.path("components").size() != 1)
      throw new IllegalArgumentException("业务组件模板只能包含一个根组件");
    asset.setTenantId(user.getTenantId());
    asset.setOwnerId(user.getId());
    asset.setTeamId(form.teamId());
    asset.setKind(form.kind());
    asset.setName(form.name().strip());
    asset.setTags(form.tags().strip());
    asset.setCoverColor(form.coverColor());
    asset.setRevision(asset.getRevision() + 1);
    asset.setUpdatedAt(Instant.now());
    assets.saveAndFlush(asset);
    PageAssetRevision snapshot = new PageAssetRevision();
    snapshot.setAssetId(asset.getId());
    snapshot.setRevision(asset.getRevision());
    snapshot.setConfigJson(form.configJson());
    snapshot.setCreatedAt(asset.getUpdatedAt());
    snapshot.setCreatedBy(actor);
    revisions.save(snapshot);
    audit.record(actor, "PAGE_ASSET_SAVED", String.valueOf(asset.getId()), "revision=" + asset.getRevision());
    return summary(asset, user);
  }

  private PageAsset readable(long id, User user) {
    PageAsset asset = assets.findByTenantIdAndId(user.getTenantId(), id)
        .orElseThrow(() -> new IllegalArgumentException("模板不存在"));
    if (asset.getOwnerId() == user.getId()) return asset;
    if (asset.getTeamId() != null && availableTeams(user).stream().anyMatch(team -> team.id() == asset.getTeamId())) return asset;
    throw new AccessDeniedException("当前账号无权访问此模板");
  }

  private User user(String actor) {
    return users.findByUsernameAndTenantId(actor, TenantContext.require()).filter(User::isEnabled)
        .orElseThrow(() -> new AccessDeniedException("账号不可用"));
  }

  private List<TeamOption> availableTeams(User user) {
    return members.findByTenantIdAndUserIdAndEnabledTrue(user.getTenantId(), user.getId()).stream()
        .map(member -> teams.findByTenantIdAndId(user.getTenantId(), member.getTeamId()).filter(Team::isEnabled).orElse(null))
        .filter(Objects::nonNull)
        .map(team -> new TeamOption(team.getId(), team.getName()))
        .toList();
  }

  private Summary summary(PageAsset asset, User user) {
    return new Summary(asset.getId(), asset.getKind(), asset.getName(), asset.getTags(), asset.getCoverColor(), asset.getTeamId(),
        asset.getRevision(), asset.getUpdatedAt(), asset.getOwnerId() == user.getId());
  }

  public record Form(@NotNull PageAsset.Kind kind, @NotBlank @Size(max = 150) String name, @NotNull @Size(max = 500) String tags,
      @Pattern(regexp = "#[0-9a-fA-F]{6}") String coverColor, @Positive Long teamId, @Min(1) Long revision,
      @NotBlank @Size(max = 8000) String configJson) {}
  public record Summary(long id, PageAsset.Kind kind, String name, String tags, String coverColor, Long teamId, long revision,
      Instant updatedAt, boolean editable) {}
  public record Revision(long revision, Instant createdAt, String createdBy) {}
  public record Content(Summary asset, long revision, String configJson) {}
  public record Catalog(List<Summary> items, List<TeamOption> teams, boolean hasMore) {}
  public record TeamOption(long id, String name) {}
}
