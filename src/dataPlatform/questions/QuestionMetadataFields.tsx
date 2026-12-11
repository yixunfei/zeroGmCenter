import { InputField } from '../components/Primitives';
import type { TeamOption, Visibility } from './types';

export type QuestionSharing = { visibility: Visibility; teamId: number | null };
export type QuestionMetadata = QuestionSharing & { name: string; description: string };
export function QuestionMetadataFields({
  value,
  onChange,
  teams,
}: {
  value: QuestionMetadata;
  onChange: (value: QuestionMetadata) => void;
  teams: TeamOption[];
}) {
  return (
    <div className="dp-form-grid">
      <InputField label="查询名称">
        <input
          required
          maxLength={160}
          value={value.name}
          onChange={(event) => onChange({ ...value, name: event.target.value })}
          placeholder="例如：本周高额充值玩家"
        />
      </InputField>
      <QuestionSharingFields value={value} onChange={(sharing) => onChange({ ...value, ...sharing })} teams={teams} />
      <InputField label="查询说明">
        <input
          maxLength={500}
          value={value.description}
          onChange={(event) => onChange({ ...value, description: event.target.value })}
        />
      </InputField>
    </div>
  );
}

export function QuestionSharingFields({
  value,
  onChange,
  teams,
}: {
  value: QuestionSharing;
  onChange: (value: QuestionSharing) => void;
  teams: TeamOption[];
}) {
  return (
    <>
      <InputField label="共享范围">
        <select
          value={value.visibility}
          onChange={(event) => {
            const visibility = event.target.value as Visibility;
            onChange({ visibility, teamId: visibility === 'TEAM' ? value.teamId : null });
          }}
        >
          <option value="PRIVATE">仅自己和平台管理员</option>
          <option value="TEAM">指定团队</option>
          <option value="PROJECT">当前项目成员</option>
        </select>
      </InputField>
      {value.visibility === 'TEAM' && (
        <InputField label="共享团队">
          <select
            required
            value={value.teamId || ''}
            onChange={(event) => onChange({ ...value, teamId: Number(event.target.value) || null })}
          >
            <option value="">请选择团队</option>
            {teams.map((team) => (
              <option key={team.id} value={team.id}>
                {team.name}
              </option>
            ))}
          </select>
        </InputField>
      )}
    </>
  );
}
