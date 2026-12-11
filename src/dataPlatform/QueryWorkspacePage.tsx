import { useRef, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { QueryStudioPage } from '../components/enterprise/EnterprisePages';
import { DatasetReaderPanel } from './datasets/DatasetReaderPanel';
import { QuestionLibrary } from './questions/QuestionLibrary';
import { JoinWorkspace } from './questions/JoinWorkspace';
import { ExecutionWorkspace } from './execution/ExecutionWorkspace';
import { DashboardsPanel } from './dashboards/DashboardsPanel';
import './data-platform.css';
import './questions/questions.css';

type Tab = 'datasets' | 'saved' | 'joined' | 'dashboards' | 'execution' | 'legacy';

export function QueryWorkspacePage() {
  const [currentTab, setCurrentTab] = useState<Tab>('datasets');
  const libraryTab = useRef<HTMLButtonElement>(null);
  const [params, setParams] = useSearchParams();
  const selection = params.get('question') ?? '';
  const id = Number(selection);
  const selected = /^[1-9]\d*$/.test(selection) && Number.isSafeInteger(id) ? id : undefined;
  const tab = selected ? 'saved' : currentTab;
  const setQuestion = (question?: number) => {
    const next = new URLSearchParams(params);
    if (question === undefined) next.delete('question');
    else next.set('question', String(question));
    setParams(next);
  };
  const setTab = (next: Tab) => {
    setCurrentTab(next);
    if (next !== 'saved' && params.has('question')) setQuestion();
  };
  return (
    <div className="data-platform">
      <nav className="dp-tabs" aria-label="查询来源">
        <button aria-current={tab === 'datasets' ? 'page' : undefined} onClick={() => setTab('datasets')}>
          新建业务查询
        </button>
        <button ref={libraryTab} aria-current={tab === 'saved' ? 'page' : undefined} onClick={() => setTab('saved')}>
          查询库
        </button>
        <button aria-current={tab === 'joined' ? 'page' : undefined} onClick={() => setTab('joined')}>
          关联查询
        </button>
        <button aria-current={tab === 'dashboards' ? 'page' : undefined} onClick={() => setTab('dashboards')}>
          看板
        </button>
        <button aria-current={tab === 'legacy' ? 'page' : undefined} onClick={() => setTab('legacy')}>
          平台预设查询与分析
        </button>
        <button aria-current={tab === 'execution' ? 'page' : undefined} onClick={() => setTab('execution')}>
          导出与计划
        </button>
      </nav>
      {tab === 'datasets' ? (
        <DatasetReaderPanel />
      ) : tab === 'saved' ? (
        <QuestionLibrary
          selected={selected}
          focusLibraryTab={() => libraryTab.current?.focus()}
          onSelect={(question) => {
            setCurrentTab('saved');
            setQuestion(question);
          }}
        />
      ) : tab === 'joined' ? (
        <JoinWorkspace />
      ) : tab === 'dashboards' ? (
        <DashboardsPanel />
      ) : tab === 'execution' ? (
        <ExecutionWorkspace />
      ) : (
        <QueryStudioPage />
      )}
    </div>
  );
}
