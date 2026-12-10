import { randomUUID } from 'expo-crypto';
import { openDatabaseAsync } from 'expo-sqlite';
import { initializeGateStore } from './gateStore';

export async function openGateStore(partition: string, key: string) {
  if (!/^[0-9a-f]{64}$/.test(key)) throw new Error('Invalid database key');
  const db = await openDatabaseAsync(partition + '.db', { useNewConnection: true });
  try {
    // Standard SQLite ignores PRAGMA key. Refuse to save visitor data without SQLCipher.
    const cipher = await db.getFirstAsync<{ cipher_version: string }>('PRAGMA cipher_version');
    if (!cipher?.cipher_version) throw new Error('Encrypted SQLite support is required');
    await db.execAsync(`PRAGMA key = "x'${key}'";`);
    return await initializeGateStore(db, randomUUID);
  } catch (error) {
    await db.closeAsync();
    throw error;
  }
}
