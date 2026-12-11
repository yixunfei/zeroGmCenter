import { apiClient } from './apiClient';

export type PageAssetKind = 'PAGE' | 'FRAGMENT' | 'COMPONENT';
export type PageAsset = {
  id: number;
  kind: PageAssetKind;
  name: string;
  tags: string;
  coverColor?: string | null;
  teamId?: number | null;
  revision: number;
  editable: boolean;
};
export type PageAssetRevision = { revision: number; createdAt: string; createdBy: string };
export type PageAssetContent = { asset: PageAsset; revision: number; configJson: string };
export type PageAssetCatalog = { items: PageAsset[]; teams: { id: number; name: string }[]; hasMore: boolean };
export type PageAssetPlacement = { name: string; route: string; references: { revision: number; count: number }[] };
export type PageAssetImpact = {
  items: { pageId: number; enabled: boolean; draft?: PageAssetPlacement; published?: PageAssetPlacement }[];
  nextAfterPageId?: number | null;
};
export type PageAssetForm = Pick<PageAsset, 'kind' | 'name' | 'tags' | 'teamId' | 'coverColor'> & {
  revision?: number;
  configJson: string;
};

const root = '/api/admin/page-assets';
export async function listPageAssets(search: string, page: number) {
  const query = new URLSearchParams({ search, page: String(page) });
  return (await apiClient<{ data: PageAssetCatalog }>(`${root}?${query}`)).data;
}
export async function listPageAssetVersions(id: number) {
  return (await apiClient<{ data: PageAssetRevision[] }>(`${root}/${id}/revisions`)).data;
}
export async function getPageAsset(id: number, revision: number, signal?: AbortSignal) {
  return (await apiClient<{ data: PageAssetContent }>(`${root}/${id}/revisions/${revision}`, { signal })).data;
}
export async function getPageAssetImpact(id: number, afterPageId: number) {
  return (await apiClient<{ data: PageAssetImpact }>(`${root}/${id}/impact?afterPageId=${afterPageId}`)).data;
}
export async function savePageAsset(form: PageAssetForm, id?: number) {
  return (
    await apiClient<{ data: PageAsset }>(id ? `${root}/${id}` : root, {
      method: id ? 'PUT' : 'POST',
      body: JSON.stringify(form),
    })
  ).data;
}
