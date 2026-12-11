import NetInfo from '@react-native-community/netinfo';
import { getIdTokenResult, type User, type IdTokenResult } from '@react-native-firebase/auth';
import { CryptoDigestAlgorithm, digestStringAsync, getRandomBytesAsync } from 'expo-crypto';
import { getItemAsync, setItemAsync } from 'expo-secure-store';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export async function gateSession(user: User) {
  const account = 'gate.' + await digestStringAsync(CryptoDigestAlgorithm.SHA256, user.uid);
  async function cachedGuard() {
    const cached = await getItemAsync(account);
    const [tenantId, guardId] = (cached ?? "").split(":");
    if (!uuid.test(tenantId ?? "") || !uuid.test(guardId ?? "")) throw new Error('Connect to verify your first sign-in');
    return guardSession(tenantId, guardId);
  }
  const network = await NetInfo.fetch();
  if (network.isConnected === false || network.isInternetReachable === false) return cachedGuard();
  let claims: IdTokenResult['claims'];
  try {
    claims = (await getIdTokenResult(user)).claims;
  } catch {
    return cachedGuard();
  }
  const tenantId = claims.tenantId;
  if (typeof tenantId !== 'string' || !uuid.test(tenantId)) throw new Error('Society access required');
  if (!Array.isArray(claims.roles) || !claims.roles.includes('GUARD')) {
    await setItemAsync(account, '');
    const residentId = claims.userId;
    if (typeof residentId !== 'string' || !uuid.test(residentId)) throw new Error('Resident account required');
    return { kind: 'RESIDENT' as const, residentId };
  }
  const guardId = claims.userId;
  if (typeof guardId !== 'string' || !uuid.test(guardId)) throw new Error('Guard account required');
  await setItemAsync(account, tenantId + ':' + guardId);
  return guardSession(tenantId, guardId);
}

function guardSession(tenantId: string, guardId: string) {
  return { kind: 'GUARD' as const, partition: 'gate.society.' + tenantId, tenantId, guardId };
}

export async function deviceSecret(partition: string, purpose: 'database' | 'sync') {
  const keyName = partition + '.' + purpose;
  const existing = await getItemAsync(keyName);
  if (existing) return existing;
  const key = Array.from(await getRandomBytesAsync(32), byte => byte.toString(16).padStart(2, '0')).join('');
  await setItemAsync(keyName, key);
  return key;
}

export function isResidentId(value: string) {
  return uuid.test(value);
}
