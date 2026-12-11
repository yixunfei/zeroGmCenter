export interface RedeemBatch {
  id: number;
  name: string;
  codeType: string;
  quantity: number;
  usedCount?: number;
  gameEnvironmentId?: number | null;
  maxUsesPerPlayer?: number;
  rewardPackageKey?: string;
  rewardJson?: string;
  startsAt?: string;
  expiresAt?: string;
  status: string;
}
export interface BatchStats {
  quantity: number;
  usedCount: number;
  reservedCount?: number;
  available: number;
}
export interface BatchPreview {
  valid?: boolean;
  estimatedRisk?: string;
  codeType?: string;
  quantity?: number;
  codeLength?: number;
  maxUses?: number;
  approvalRequired?: boolean;
  errors?: string[];
  sampleCodes?: string[];
}
export const initialDraft = {
  batchName: '',
  codeType: 'RANDOM',
  fixedCode: '',
  quantity: 10,
  codePrefix: '',
  codeLength: 16,
  checksumEnabled: false,
  maxUses: 1,
  scopeToEnvironment: false,
  maxUsesPerPlayer: 1,
  startsAt: '',
  expiresAt: '',
  channels: '',
  zoneIds: '',
  platforms: 'PC,Mobile',
  rewardPackageKey: '',
  rewardVersion: '',
  reward: '',
  approvalRequired: false,
};
export type BatchDraft = typeof initialDraft;
export type SetDraftField = <K extends keyof BatchDraft>(key: K, value: BatchDraft[K]) => void;
