import { useEffect, useState } from 'react';
import { Activity, Download } from 'lucide-react';
import { getAnalytics, type AnalyticsQuery } from '../adminApi';
import { useNotice } from '../notifications';

function TrendChart({ values }: { values: Record<string, number> }) {
  const points = Object.entries(values || {}).sort(([a], [b]) => a.localeCompare(b));
  if (!points.length) return <p className="muted">暂无趋势数据</p>;
  const max = Math.max(...points.map(([, value]) => Number(value)), 1),
    width = 640,
    height = 220;
  const coords = points.map(([, value], index) => [
    points.length === 1 ? width / 2 : (index * width) / (points.length - 1),
    height - (Number(value) / max) * (height - 24),
  ]);
  return (
    <div className="trend-chart">
      <svg viewBox={`0 0 ${width} ${height + 30}`} role="img" aria-label="每日收入趋势">
        <line x1="0" y1={height} x2={width} y2={height} stroke="#e7ebf2" />
        <polyline fill="none" stroke="#5274f6" strokeWidth="4" points={coords.map(([x, y]) => `${x},${y}`).join(' ')} />
        {coords.map(([x, y], i) => (
          <g key={points[i][0]}>
            <circle cx={x} cy={y} r="5" fill="#fff" stroke="#5274f6" strokeWidth="3">
              <title>
                {points[i][0]}: {points[i][1]}
              </title>
            </circle>
            <text x={x} y={height + 20} textAnchor="middle" fontSize="11" fill="#8b96a8">
              {points[i][0].slice(5)}
            </text>
          </g>
        ))}
      </svg>
    </div>
  );
}
function FunnelChart({ value }: { value: Record<string, any> }) {
  const rows = Object.entries(value || {}).map(([key, item]: [string, any]) => ({ key, ...(item || {}) }));
  if (!rows.length) return <p className="muted">暂无漏斗数据</p>;
  const first = Math.max(Number(rows[0].players || 0), 1);
  return (
    <div className="funnel-list">
      {rows.map((row, index) => (
        <div className="funnel-row" key={row.key}>
          <span className="funnel-label">{row.stepName || `第 ${index + 1} 步`}</span>
          <div className="funnel-track">
            <div
              className="funnel-bar"
              style={{ width: `${Math.max(8, (Number(row.players || 0) / first) * 100)}%` }}
            />
          </div>
          <b>{Number(row.players || 0).toLocaleString()}</b>
          <small>{(Number(row.conversionRate || 0) * 100).toFixed(1)}%</small>
        </div>
      ))}
    </div>
  );
}
function CohortChart({ value }: { value: Record<string, Record<string, number>> }) {
  const rows = Object.entries(value || {});
  if (!rows.length) return <p className="muted">暂无 cohort 数据</p>;
  return (
    <div style={{ overflowX: 'auto' }}>
      <table>
        <thead>
          <tr>
            <th>注册日期</th>
            {['D0', 'D1', 'D3', 'D7', 'D14', 'D30'].map((d) => (
              <th key={d}>{d}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map(([date, cells]) => (
            <tr key={date}>
              <td>{date}</td>
              {['D0', 'D1', 'D3', 'D7', 'D14', 'D30'].map((d) => (
                <td key={d}>{(Number(cells?.[d] || 0) * 100).toFixed(1)}%</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
function csvDownload(data: Record<string, unknown>) {
  const rows = [
    ['指标', '值'],
    ...Object.entries(data)
      .filter(([, v]) => typeof v !== 'object')
      .map(([k, v]) => [k, String(v)]),
  ];
  const csv = '\ufeff' + rows.map((row) => row.map((v) => `"${v.replace(/"/g, '""')}"`).join(',')).join('\n');
  const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8' }));
  const a = document.createElement('a');
  a.href = url;
  a.download = 'analytics.csv';
  a.click();
  URL.revokeObjectURL(url);
}
export function AnalyticsDashboard() {
  const [dates, setDates] = useState({
    from: new Date(Date.now() - 29 * 86400000).toISOString().slice(0, 10),
    to: new Date().toISOString().slice(0, 10),
  });
  const [filters, setFilters] = useState({ granularity: 'day' as 'day' | 'week' | 'month', channel: '', region: '' });
  const [data, setData] = useState<Record<string, any>>({});
  const [loading, setLoading] = useState(false);
  const notice = useNotice();
  const load = () => {
    setLoading(true);
    const query: AnalyticsQuery = { ...dates, ...filters };
    Promise.all(
      ['overview', 'retention', 'revenue', 'conversion', 'cohort'].map((endpoint) =>
        getAnalytics(endpoint as any, query).then((response) => [endpoint, (response as any).data ?? response]),
      ),
    )
      .then((entries) => {
        setData(Object.fromEntries(entries));
        notice.success('分析数据已更新');
      })
      .catch((e) => notice.error(e, '分析数据加载失败'))
      .finally(() => setLoading(false));
  };
  useEffect(load, []);
  const overview = data.overview || {},
    revenue = data.revenue || {};
  const update = (key: string, value: string) => setFilters({ ...filters, [key]: value });
  return (
    <>
      <div className="page-title">
        <div>
          <h1>数据分析</h1>
          <p>实时查看活跃、流水、转化与留存表现</p>
        </div>
        <button className="outline" onClick={() => csvDownload({ ...overview, ...revenue })}>
          <Download size={15} />
          导出 CSV
        </button>
      </div>
      <div className="analytics-filter">
        <label>
          开始日期
          <input type="date" value={dates.from} onChange={(e) => setDates({ ...dates, from: e.target.value })} />
        </label>
        <label>
          结束日期
          <input type="date" value={dates.to} onChange={(e) => setDates({ ...dates, to: e.target.value })} />
        </label>
        <label>
          粒度
          <select value={filters.granularity} onChange={(e) => update('granularity', e.target.value)}>
            <option value="day">按日</option>
            <option value="week">按周</option>
            <option value="month">按月</option>
          </select>
        </label>
        <label>
          渠道
          <input placeholder="全部渠道" value={filters.channel} onChange={(e) => update('channel', e.target.value)} />
        </label>
        <label>
          区域
          <input placeholder="全部区域" value={filters.region} onChange={(e) => update('region', e.target.value)} />
        </label>
        <button className="primary" onClick={load} disabled={loading}>
          查询
        </button>
      </div>
      {loading ? (
        <div className="panel">
          <p className="muted">正在加载分析数据…</p>
        </div>
      ) : (
        <>
          <div className="stats">
            {[
              ['独立活跃玩家', overview.uniquePlayers, '查询区间', 'blue'],
              ['WAU', overview.wau, '滚动 7 天', 'green'],
              [
                '总流水',
                revenue.revenue,
                `${Number(revenue.successfulOrders || 0).toLocaleString()} 笔成功订单`,
                'orange',
              ],
              ['ARPU', revenue.arpu, '每活跃玩家收入', 'purple'],
              ['ARPPU', revenue.arppu, '每付费玩家收入', 'purple'],
              ['LTV', revenue.ltv, '生命周期价值', 'orange'],
            ].map(([label, val, hint, color]) => (
              <div className="stat" key={String(label)}>
                <div className={`stat-icon ${color}`}>
                  <Activity size={20} />
                </div>
                <div>
                  <span>{label}</span>
                  <b>{typeof val === 'number' ? val.toLocaleString() : String(val || 0)}</b>
                  <small>{hint}</small>
                </div>
              </div>
            ))}
          </div>
          <div className="grid two">
            <div className="panel">
              <div className="panel-head">
                <h3>按日收入趋势</h3>
                <span>按日聚合</span>
              </div>
              <TrendChart values={revenue.dailyRevenue || {}} />
            </div>
            <div className="panel">
              <div className="panel-head">
                <h3>转化漏斗</h3>
              </div>
              <FunnelChart value={data.conversion} />
            </div>
          </div>
          <div className="panel analytics-visual-panel">
            <div className="panel-head">
              <h3>Cohort 留存矩阵</h3>
              <span>D0 / D1 / D3 / D7 / D14 / D30</span>
            </div>
            <CohortChart value={data.cohort} />
          </div>
        </>
      )}
    </>
  );
}
