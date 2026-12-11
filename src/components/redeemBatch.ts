export function redeemBatchPayload(form: Record<string, unknown>) {
  const { scopeToEnvironment, maxUsesPerPlayer, ...fields } = form;
  const timestamp = (value: unknown) => {
    if (!value) return null;
    const date = new Date(String(value));
    if (!Number.isFinite(date.getTime())) throw new Error('请输入有效的兑换码时间');
    return date.toISOString();
  };
  return {
    ...fields,
    quantity: form.codeType === 'FIXED' ? 1 : Number(form.quantity),
    codeLength: Number(form.codeLength),
    maxUses: Number(form.maxUses),
    ...(scopeToEnvironment === true
      ? { scopeToEnvironment, approvalRequired: true, maxUsesPerPlayer: Number(maxUsesPerPlayer) }
      : {}),
    startsAt: timestamp(form.startsAt),
    expiresAt: timestamp(form.expiresAt),
  };
}
