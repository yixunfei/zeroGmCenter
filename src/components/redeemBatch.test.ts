import { expect, it } from 'vitest';
import { redeemBatchPayload } from './redeemBatch';

it('serializes datetime-local inputs as instants and normalizes fixed-code quantity', () => {
  const input = '2027-01-01T09:30';
  expect(
    redeemBatchPayload({ codeType: 'FIXED', quantity: '10', codeLength: '16', maxUses: '5', startsAt: input }),
  ).toMatchObject({
    quantity: 1,
    codeLength: 16,
    maxUses: 5,
    startsAt: new Date(input).toISOString(),
    expiresAt: null,
  });
});
