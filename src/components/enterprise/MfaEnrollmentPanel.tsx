import { useEffect, useState, type FormEvent } from 'react';
import { useAuth } from '../../auth';
import { useNotice } from '../../notifications';
import { resourceRequest } from './useResourceList';

type Factor = { id: number; factorType: string; secretReference: string; confirmed: boolean };
type MfaStatus = { required: boolean; active: boolean; factors: Factor[]; recoveryCodesRemaining?: number };

export function MfaEnrollmentPanel() {
  const [status, setStatus] = useState<MfaStatus>();
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [visibleRecoveryCodes, setVisibleRecoveryCodes] = useState<string[]>([]);
  const { error, success } = useNotice();
  const { login, logout } = useAuth();
  useEffect(() => {
    let active = true;
    resourceRequest<MfaStatus>('/api/security/mfa')
      .then((result) => {
        if (active) setStatus(result);
      })
      .catch((failure) => {
        if (active) error(failure, '多因素认证状态加载失败');
      });
    return () => {
      active = false;
    };
  }, [error]);
  const factor = status?.factors?.find((item) => item.factorType === 'TOTP');
  const freshCodeEntered = /^[0-9]{6}$/.test(code);
  const proofEntered = freshCodeEntered || /^R-[a-zA-Z0-9_-]{22}$/.test(code);

  const enroll = async () => {
    setBusy(true);
    try {
      await resourceRequest('/api/security/mfa/enroll', 'POST', { factorType: 'TOTP' });
      setStatus(await resourceRequest<MfaStatus>('/api/security/mfa'));
    } catch (failure) {
      error(failure, '创建密钥引用失败');
    } finally {
      setBusy(false);
    }
  };

  const changeRecoveryCodes = async (revoke: boolean) => {
    if (!freshCodeEntered || busy) return;
    setBusy(true);
    try {
      if (revoke) {
        await resourceRequest('/api/security/mfa/recovery-codes/revoke', 'POST', { code });
        setVisibleRecoveryCodes([]);
        success('未使用的恢复码已撤销');
      } else {
        const result = await resourceRequest<{ codes: string[] }>('/api/security/mfa/recovery-codes', 'POST', { code });
        setVisibleRecoveryCodes(result.codes);
        success('恢复码已生成');
      }
      setCode('');
      setStatus(await resourceRequest<MfaStatus>('/api/security/mfa'));
    } catch (failure) {
      error(failure, '恢复码操作失败');
    } finally {
      setBusy(false);
    }
  };

  const reverify = async () => {
    if (!proofEntered || busy) return;
    setBusy(true);
    try {
      const { token } = await resourceRequest<{ token: string }>('/api/auth/mfa/reverify', 'POST', { code });
      await login(token);
      setCode('');
      setStatus(await resourceRequest<MfaStatus>('/api/security/mfa'));
      success('已重新验证多因素认证');
    } catch (failure) {
      error(failure, '重新验证失败');
    } finally {
      setBusy(false);
    }
  };

  const updateFactor = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!factor || factor.confirmed) return;
    await setFactor(false);
  };

  const setFactor = async (disable: boolean) => {
    setBusy(true);
    try {
      await resourceRequest(`/api/security/mfa/${disable ? 'disable' : 'confirm'}`, 'POST', {
        factorType: 'TOTP',
        code,
      });
      success(disable ? '多因素认证已停用，请重新登录' : '多因素认证已启用，请重新登录');
      await logout();
    } catch (failure) {
      error(failure, '认证设置更新失败');
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="panel config-form">
      <div className="panel-head">
        <div>
          <h3>多因素认证</h3>
          <span>{status ? (status.active ? '已启用' : '未启用') : '加载中'}</span>
          {status?.active && <span> · 剩余恢复码 {status.recoveryCodesRemaining ?? 0}</span>}
        </div>
      </div>
      {status && !factor && (
        <button type="button" className="outline" disabled={busy} onClick={enroll}>
          创建密钥引用
        </button>
      )}
      {factor && (
        <form onSubmit={updateFactor}>
          {!factor.confirmed && (
            <p>
              配置密钥引用 <code>{factor.secretReference}</code>，再输入认证器生成的验证码。
            </p>
          )}
          <label>
            {factor.confirmed ? '动态验证码或恢复码' : '动态验证码'}
            <input
              value={code}
              onChange={(event) => setCode(event.target.value)}
              autoComplete="one-time-code"
              inputMode={factor.confirmed ? 'text' : 'numeric'}
              pattern={factor.confirmed ? undefined : '[0-9]{6}'}
              maxLength={factor.confirmed ? 24 : 6}
              required
            />
          </label>
          {factor.confirmed ? (
            <div className="op-actions">
              <button type="button" className="primary" disabled={busy || !proofEntered} onClick={reverify}>
                重新验证
              </button>
              <button
                type="button"
                className="outline"
                disabled={busy || !freshCodeEntered}
                onClick={() => changeRecoveryCodes(false)}
              >
                生成恢复码
              </button>
              <button
                type="button"
                className="outline"
                disabled={busy || !freshCodeEntered || !status?.recoveryCodesRemaining}
                onClick={() => changeRecoveryCodes(true)}
              >
                撤销未使用的恢复码
              </button>
              {!status?.required && (
                <button
                  type="button"
                  className="outline"
                  disabled={busy || !freshCodeEntered}
                  onClick={() => setFactor(true)}
                >
                  停用认证器
                </button>
              )}
            </div>
          ) : (
            <button type="submit" className="primary" disabled={busy}>
              确认启用
            </button>
          )}
        </form>
      )}
      {visibleRecoveryCodes.length > 0 && (
        <div>
          <p>请在离开页面前保存恢复码。每个恢复码只可使用一次。</p>
          <textarea aria-label="新恢复码" readOnly value={visibleRecoveryCodes.join('\n')} rows={8} />
          <button type="button" className="outline" onClick={() => setVisibleRecoveryCodes([])}>
            隐藏恢复码
          </button>
        </div>
      )}
    </section>
  );
}
