// The fixture authority is narrower than SQL identifier validity.
export const TEMP_SCHEMA_PATTERN = /^h04_fx_[a-z0-9]+(?:_[a-z0-9]+)*$/;
export function validateSchemaName(schema) {
  if (typeof schema !== 'string' || !/^[a-z][a-z0-9_]{0,63}$/.test(schema))
    throw new Error('invalid fixture schema identifier');
  if (schema !== 'game' && !TEMP_SCHEMA_PATTERN.test(schema))
    throw new Error('schema is not an authorized MySQL fixture target');
  return schema;
}
export function validateTemporarySchema(schema) {
  validateSchemaName(schema);
  if (!TEMP_SCHEMA_PATTERN.test(schema)) throw new Error('temporary fixture schema required');
  return schema;
}
