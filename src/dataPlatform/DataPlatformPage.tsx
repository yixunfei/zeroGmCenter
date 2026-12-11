import { useState } from 'react';
import { ArrowUpRight, Database, GitBranch, Layers, Search } from 'lucide-react';
import { hasAllowedRole, useAuth } from '../auth';
import { ResourceAdmin } from '../components/ResourceAdmin';
import { DataSourceEnterprisePanel } from '../components/DataSourceEnterprisePanel';
import { ConnectionsPanel } from './connections/ConnectionsPanel';
import { DatasetsPanel } from './datasets/DatasetsPanel';
import { DatasetReaderPanel } from './datasets/DatasetReaderPanel';
import './data-platform.css';
import './questions/questions.css';

type Tab = 'connections' | 'datasets' | 'read' | 'fixed';
export function DataPlatformPage() {
  const { user } = useAuth();
  const admin = !!user && hasAllowedRole(user, ['ADMIN']);
  const [tab, setTab] = useState<Tab>(admin ? 'connections' : 'read');
  const tabs = admin
    ? [
        { key: 'connections' as const, label: '数据连接', icon: Database },
        { key: 'datasets' as const, label: '数据集与路由', icon: GitBranch },
        { key: 'read' as const, label: '读取预览', icon: Search },
        { key: 'fixed' as const, label: '固定查询配置', icon: Layers },
      ]
    : [{ key: 'read' as const, label: '授权数据查询', icon: Search }];
  return (
    <div className="data-platform">
      <header className="dp-hero">
        <div>
          <span className="dp-eyebrow">DATA WORKSPACE</span>
          <h1>把分散的数据，接入业务。</h1>
          <p>
            从数据库到游戏接口，按每个项目的实际部署组织数据。
            <br />
            统一查询入口，保留灵活的数据来源。
          </p>
        </div>
        <div className="dp-hero-aside">
          <Database size={36} strokeWidth={1.3} />
          <span>5 种数据库 + API</span>
          <small>独占、共享、分服与混合配置</small>
          <a href="/queries">
            前往查询工作台 <ArrowUpRight size={14} />
          </a>
        </div>
      </header>
      <nav className="dp-tabs" aria-label="数据工作台">
        {tabs.map(({ key, label, icon: Icon }) => (
          <button key={key} aria-current={tab === key ? 'page' : undefined} onClick={() => setTab(key)}>
            <Icon size={16} />
            {label}
          </button>
        ))}
      </nav>
      {tab === 'connections' && admin && <ConnectionsPanel />}
      {tab === 'datasets' && admin && <DatasetsPanel />}
      {tab === 'read' && <DatasetReaderPanel />}
      {tab === 'fixed' && admin && (
        <div className="dp-workspace">
          <p className="dp-help">维护已配置的固定 SQL 查询与 API 资源。新数据接入使用“数据连接”和“数据集与路由”。</p>
          <ResourceAdmin resource="data-sources" />
          <DataSourceEnterprisePanel />
        </div>
      )}
    </div>
  );
}
