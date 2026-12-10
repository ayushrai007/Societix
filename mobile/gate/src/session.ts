import NetInfo from '@react-native-community/netinfo';
import { getIdTokenResult, type User, type IdTokenResult } from '@react-native-firebase/auth';
import { CryptoDigestAlgorithm, digestStringAsync, getRandomBytesAsync } from 'expo-crypto';
import { getItemAsync, setItemAsync } from 'expo-secure-store';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export async function gateSession(user: User) {
  const account = 'gate.' + await digestStringAsync(CryptoDigestAlgorithm.SHA256, user.uid);
  async function cachedGuard() {
    const cached = await getItemAsync(account);
    if (!cached || !uuid.test(cached)) throw new Error('Connect to verify your first sign-in');
    return { kind: 'GUARD' as const, partition: account + '.' + cached, tenantId: cached };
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
  await setItemAsync(account, tenantId);
  return { kind: 'GUARD' as const, partition: account + '.' + tenantId, tenantId };
}

export async function databaseKey(partition: string) {
  const keyName = partition + '.key';
  const existing = await getItemAsync(keyName);
  if (existing) return existing;
  const key = Array.from(await getRandomBytesAsync(32), byte => byte.toString(16).padStart(2, '0')).join('');
  await setItemAsync(keyName, key);
  return key;
}

export function isResidentId(value: string) {
  return uuid.test(value);
}
