import { useEffect, useState, type FormEvent } from 'react';
import { resourceRequest, useResourceList } from './useResourceList';

type Link = { id: number; userId: number; issuer: string; enabled: boolean };

export function OidcLinksPanel() {
  const [enabled, setEnabled] = useState(false);
  useEffect(() => {
    let active = true;
    resourceRequest<{ enabled: boolean }>('/api/auth/oidc/status')
      .then((result) => {
        if (active) setEnabled(result.enabled);
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, []);
  return enabled ? <OidcLinks /> : null;
}

function OidcLinks() {
  const links = useResourceList<Link>('/api/security/oidc/links');
  const [userId, setUserId] = useState('');
  const [subject, setSubject] = useState('');
  const bind = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (
      await links.act(
        () => resourceRequest('/api/security/oidc/links', 'POST', { userId: Number(userId), subject }),
        '单点登录账号已绑定',
      )
    ) {
      setUserId('');
      setSubject('');
    }
  };
  const revoke = (link: Link) => {
    if (window.confirm(`撤销用户 ${link.userId} 的单点登录绑定？`)) {
      void links.act(() => resourceRequest(`/api/security/oidc/links/${link.id}/revoke`, 'POST'), '单点登录绑定已撤销');
    }
  };
  return (
    <section className="panel config-form">
      <div className="panel-head">
        <h3>单点登录账号绑定</h3>
      </div>
      <form onSubmit={bind}>
        <div className="inline-fields">
          <label>
            本地用户 ID
            <input type="number" min={1} required value={userId} onChange={(e) => setUserId(e.target.value)} />
          </label>
          <label>
            身份提供方主体（sub）
            <input maxLength={255} required value={subject} onChange={(e) => setSubject(e.target.value)} />
          </label>
        </div>
        <button type="submit" className="primary" disabled={links.busy}>
          绑定账号
        </button>
      </form>
      {links.items.length > 0 && (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>本地用户 ID</th>
                <th>签发方</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {links.items.map((link) => (
                <tr key={link.id}>
                  <td>{link.userId}</td>
                  <td>{link.issuer}</td>
                  <td>{link.enabled ? '已绑定' : '已撤销'}</td>
                  <td>
                    {link.enabled && (
                      <button type="button" className="outline" disabled={links.busy} onClick={() => revoke(link)}>
                        撤销绑定
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
