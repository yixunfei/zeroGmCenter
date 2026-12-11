export type OperationKind = 'mails' | 'announcements' | 'redeem-codes' | 'regions' | 'data-mutations';
export type FieldType = 'text' | 'textarea' | 'number' | 'select' | 'json' | 'datetime-local';
export type OperationField = {
  key: string;
  label: string;
  type: FieldType;
  required?: boolean;
  placeholder?: string;
  options?: string[];
  help?: string;
};
export type OperationDefinition = {
  kind: OperationKind;
  title: string;
  description: string;
  fields: OperationField[];
  defaults: Record<string, unknown>;
  dangerous: boolean;
};
export type OperationPreview = {
  kind: string;
  dryRun: boolean;
  valid: boolean;
  targetCount: number;
  errors: string[];
  warnings: string[];
  normalizedBody: Record<string, unknown>;
};
export type OperationResult = {
  operationId: string;
  status: string;
  idempotencyKey: string;
  targetCount: number;
  message: string;
};
