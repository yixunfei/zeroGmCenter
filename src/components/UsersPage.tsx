import { useEffect, useState } from 'react';
import { apiClient } from '../apiClient';
import { Permission } from './Permission';
import { useNotice } from '../notifications';

type User = { id: number; username: string; role: string; enabled: boolean };
export function UsersPage({
  PageTitle,
}: {
  PageTitle: (p: { title: string; desc: string; action?: React.ReactNode }) => React.ReactNode;
}) {
  const [users, setUsers] = useState<User[]>([]);
  const [loading, setLoading] = useState(true);
  const notice = useNotice();
  const load = () => {
    setLoading(true);
    apiClient<any>('/api/users?size=100')
      .then((r) => setUsers(r.data?.content || r.content || []))
      .catch((e) => notice.error(e, '用户加载失败'))
      .finally(() => setLoading(false));
  };
  useEffect(load, []);
  const toggle = async (u: User) => {
    try {
      await apiClient(`/api/users/${u.id}/enabled`, { method: 'PATCH', body: JSON.stringify({ enabled: !u.enabled }) });
      notice.success(u.enabled ? '用户已禁用' : '用户已启用');
      load();
    } catch (e: any) {
      notice.error(e, '操作失败');
    }
  };
  return (
    <>
      <PageTitle title="用户管理" desc="管理运营账号、角色和访问状态" />
      <div className="panel table-panel">
        <div className="toolbar">
          <button className="outline" onClick={load}>
            刷新
          </button>
        </div>
        {loading ? (
          <p className="muted" style={{ padding: 20 }}>
            正在加载用户…
          </p>
        ) : (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>账号</th>
                  <th>角色</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {users.map((u) => (
                  <tr key={u.id}>
                    <td>{u.username}</td>
                    <td>{u.role}</td>
                    <td>
                      <span className={'badge ' + (u.enabled ? 'success' : 'danger')}>
                        {u.enabled ? '启用' : '禁用'}
                      </span>
                    </td>
                    <td>
                      <Permission permission="users:manage">
                        <button className="outline" onClick={() => toggle(u)}>
                          {u.enabled ? '禁用' : '启用'}
                        </button>
                      </Permission>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </>
  );
}
