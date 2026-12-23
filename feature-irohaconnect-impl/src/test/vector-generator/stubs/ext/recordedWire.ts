// Harness stub: the wallet's own wire module, except that a key agreement without entropy uses the recording's.
import { agreeIrohaConnectKeys as agree } from '../svc/wire.ts';
export * from '../svc/wire.ts';
export const agreeIrohaConnectKeys: typeof agree = (parsed, entropy) =>
  agree(parsed, entropy ?? (globalThis as unknown as { irohaConnectEntropy: Uint8Array }).irohaConnectEntropy.slice());
