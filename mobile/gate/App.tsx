import {
  getAuth, onAuthStateChanged, signInWithPhoneNumber, signOut, type User, type ConfirmationResult,
} from '@react-native-firebase/auth';
import NetInfo from '@react-native-community/netinfo';
import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, FlatList, SafeAreaView, StyleSheet, Text, TextInput, View } from 'react-native';
import { gateApi } from './src/api';
import { refreshUnits, synchronize, type Operation, type Unit, type Visit } from './src/protocol';
import { deviceSecret, gateSession } from './src/session';
import { openGateStore } from './src/store';

type Store = Awaited<ReturnType<typeof openGateStore>>;

export default function App() {
  const [user, setUser] = useState<User | null | undefined>();
  useEffect(() => onAuthStateChanged(getAuth(), setUser), []);
  return (
    <SafeAreaView style={styles.screen}>
      <Text style={styles.title}>Societix Gate</Text>
      {user === undefined ? <Text>Opening…</Text> : user ? <Workspace key={user.uid} user={user} /> : <SignIn />}
    </SafeAreaView>
  );
}

function SignIn() {
  const [phone, setPhone] = useState('');
  const [code, setCode] = useState('');
  const [confirmation, setConfirmation] = useState<ConfirmationResult>();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  async function submit() {
    setBusy(true);
    setMessage('');
    try {
      if (confirmation) await confirmation.confirm(code.trim());
      else setConfirmation(await signInWithPhoneNumber(getAuth(), phone.trim()));
    } catch {
      setMessage('Sign-in failed. Check the number or code and try again.');
    } finally {
      setBusy(false);
    }
  }
  return <>
    <TextInput style={styles.input} accessibilityLabel="Phone number" placeholder="+91 phone number"
      keyboardType="phone-pad" value={phone} onChangeText={setPhone} editable={!confirmation} />
    {confirmation && <TextInput style={styles.input} placeholder="Verification code" keyboardType="number-pad"
      value={code} onChangeText={setCode} />}
    <Button title={confirmation ? 'Verify code' : 'Send code'} disabled={busy} onPress={submit} />
    <Text accessibilityLiveRegion="polite">{message}</Text>
  </>;
}

function Workspace({ user }: { user: User }) {
  const [store, setStore] = useState<{ store: Store; guardId: string; device: { tenantId: string; id: string; secret: string } }>();
  const [resident, setResident] = useState<string>();
  const [error, setError] = useState('');
  useEffect(() => {
    let active = true;
    let opened: Store | undefined;
    void (async () => {
      const session = await gateSession(user);
      if (session.kind === 'RESIDENT') {
        if (active) setResident(session.residentId);
        return;
      }
      opened = await openGateStore(session.partition, await deviceSecret(session.partition, 'database'));
      const device = { tenantId: session.tenantId, id: await opened.deviceId(),
        secret: await deviceSecret(session.partition, 'sync') };
      if (active) setStore({ store: opened, guardId: session.guardId, device });
      else await opened.close();
    })().catch(() => {
      if (active) setError('Gate setup failed. Connect and check that your account is approved.');
    });
    return () => {
      active = false;
      void opened?.close();
    };
  }, [user]);
  async function endShift() {
    try {
      if (store) {
        const network = await NetInfo.fetch();
        if (!network.isConnected || network.isInternetReachable === false) {
          setError('Connect before signing out. A new guard must sign in online.');
          return;
        }
        if ((await store.store.pending()).length > 0) {
          Alert.alert('Check-ins waiting to sync', 'The next guard for this society can sync them on this tablet.', [
            { text: 'Stay signed in', style: 'cancel' },
            { text: 'Sign out', onPress: () => { void signOut(getAuth()).catch(() => setError('Could not sign out.')); } },
          ]);
          return;
        }
      }
      await signOut(getAuth());
    } catch {
      setError('Could not sign out.');
    }
  }

  return <>
    <Button title="Sign out" onPress={() => void endShift()} disabled={!store && !resident && !error} />
    {error && <Text accessibilityLiveRegion="polite">{error}</Text>}
    {store ? <GuardDesk user={user} store={store.store} guardId={store.guardId} device={store.device} /> : resident ? <ResidentDesk user={user} /> :
      <Text accessibilityLiveRegion="polite">{!error && 'Loading your society…'}</Text>}
  </>;
}

function GuardDesk({ user, store, guardId, device }: {
  user: User; store: Store; guardId: string; device: { tenantId: string; id: string; secret: string };
}) {
  const api = useMemo(() => gateApi(user, device), [user, device]);
  const [search, setSearch] = useState('');
  const [units, setUnits] = useState<Unit[]>([]);
  const [unit, setUnit] = useState<Unit>();
  const [directoryRevision, setDirectoryRevision] = useState(0);
  const [name, setName] = useState('');
  const [status, setStatus] = useState('');
  const [syncStatus, setSyncStatus] = useState('Waiting to sync');
  const [visits, setVisits] = useState<Visit[]>([]);
  const saving = useRef(false);

  useEffect(() => {
    let active = true;
    void store.searchUnits(search).then(results => { if (active) setUnits(results); }).catch(() => {});
    return () => { active = false; };
  }, [search, store, directoryRevision]);

  useEffect(() => {
    let active = true;
    let syncing = false;
    async function sync() {
      if (syncing || !active) return;
      syncing = true;
      try {
        await synchronize(store, api);
        await refreshUnits(store, api.units);
        if (active) setDirectoryRevision(revision => revision + 1);
        const rows = await store.visits();
        if (active) {
          setVisits(rows);
          setSyncStatus('Synced');
        }
      } catch {
        if (active) setSyncStatus('Sync paused. Local check-in is available.');
      } finally {
        syncing = false;
      }
    }
    void store.visits().then(rows => { if (active) setVisits(rows); }).catch(() => {});
    const unsubscribe = NetInfo.addEventListener(state => {
      if (state.isConnected && state.isInternetReachable !== false) void sync();
      else setSyncStatus('Offline. Local check-in is available.');
    });
    const timer = setInterval(() => void sync(), 15000);
    return () => {
      active = false;
      unsubscribe();
      clearInterval(timer);
    };
  }, [api, store]);

  async function save() {
    if (saving.current) return;
    if (!unit || !name.trim()) {
      setStatus('Select a flat and enter the visitor name.');
      return;
    }
    saving.current = true;
    try {
      await store.checkIn(unit.unitId, name.trim(), guardId);
      setName('');
      setStatus('Check-in saved on this tablet.');
      void store.visits().then(setVisits).catch(() => {});
    } catch {
      setStatus('Could not save check-in. Try again.');
    } finally {
      saving.current = false;
    }
  }

  async function confirmRetry(visit: Visit) {
    try {
      await refreshUnits(store, api.units);
      setDirectoryRevision(revision => revision + 1);
      const flat = await store.retryUnit(visit.operationId);
      if (!flat) {
        setStatus('This flat is no longer available. The original check-in is still saved.');
        return;
      }
      Alert.alert('Retry saved check-in',
        `Confirm the visitor is still expected by the current occupants of ${flat.label}. ` +
        'Check the tablet time before retrying.', [
          { text: 'Cancel', style: 'cancel' },
          { text: 'Retry check-in', onPress: () => {
            void store.retryCheckIn(visit.operationId, flat.routingVersion).then(async () => {
              setStatus('Check-in queued to sync.');
              setVisits(await store.visits());
            }).catch(() => setStatus('Could not queue the retry. Refresh and confirm the flat again.'));
          } },
        ]);
    } catch {
      setStatus('Connect to refresh the flat before retrying. Your check-in is still saved.');
    }
  }

  return <>
    <Text style={styles.heading}>Visitor check-in</Text>
    <TextInput style={styles.input} value={search} onChangeText={value => { setSearch(value); setUnit(undefined); }}
      placeholder="Find a flat" autoCorrect={false} accessibilityLabel="Find a flat" />
    {unit ? <Text>Selected flat: {unit.label}{unit.wing ? ' · ' + unit.wing : ''}</Text> :
      <View style={styles.unitPicker}>
        <FlatList data={units} keyExtractor={item => item.unitId} keyboardShouldPersistTaps="handled"
          ListEmptyComponent={<Text>No matching flats in the tablet directory.</Text>}
          renderItem={({ item }) => <Button title={[item.label, item.wing, item.floor].filter(Boolean).join(' · ')}
            onPress={() => setUnit(item)} />} />
      </View>}
    {unit && <Button title="Change flat" onPress={() => setUnit(undefined)} />}
    <TextInput style={styles.input} value={name} onChangeText={setName} placeholder="Visitor name"
      maxLength={120} accessibilityLabel="Visitor name" />
    <Button title="Save check-in" onPress={save} />
    <Text accessibilityLiveRegion="polite">{status}</Text>
    <Text accessibilityLiveRegion="polite">{syncStatus}</Text>
    <FlatList data={visits} keyExtractor={visit => visit.visitId} renderItem={({ item }) =>
      <View style={styles.row}>
        <Text>{item.visitorName} · {item.rejected ? 'Needs review' : item.decision}</Text>
        {item.rejected && <Button title="Review and retry" onPress={() => void confirmRetry(item)} />}
      </View>} />
  </>;
}

function ResidentDesk({ user }: { user: User }) {
  const api = useMemo(() => gateApi(user), [user]);
  const [visits, setVisits] = useState<Operation[]>([]);
  const [message, setMessage] = useState('');
  useEffect(() => {
    let active = true;
    async function refresh() {
      try {
        const rows = await api.pending();
        if (active) setVisits(rows);
      } catch {
        if (active) setMessage('Connect to see visitors waiting for a decision.');
      }
    }
    void refresh();
    const timer = setInterval(() => void refresh(), 15000);
    return () => { active = false; clearInterval(timer); };
  }, [api]);
  async function decide(visitId: string, decision: 'APPROVED' | 'DENIED') {
    try {
      await api.decide(visitId, decision);
      setVisits(rows => rows.filter(row => row.visitId !== visitId));
      setMessage('Decision sent to the gate.');
    } catch {
      setMessage('Could not record the decision. Refresh and try again.');
    }
  }
  return <>
    <Text style={styles.heading}>Visitors waiting</Text>
    <Text accessibilityLiveRegion="polite">{message}</Text>
    <FlatList data={visits} keyExtractor={visit => visit.visitId} renderItem={({ item }) =>
      <View style={styles.row}>
        <Text>{item.visitorName}</Text>
        <Button title="Approve" onPress={() => void decide(item.visitId, 'APPROVED')} />
        <Button title="Deny" onPress={() => void decide(item.visitId, 'DENIED')} />
      </View>} />
  </>;
}

const styles = StyleSheet.create({
  screen: { flex: 1, padding: 24, gap: 12, backgroundColor: '#f5f7fb' },
  title: { fontSize: 32, fontWeight: '700', color: '#0f1c3f' },
  heading: { fontSize: 24, fontWeight: '600', color: '#0f1c3f' },
  input: { minHeight: 52, padding: 12, borderColor: '#586882', borderWidth: 1, borderRadius: 8 },
  row: { paddingVertical: 12 },
  unitPicker: { maxHeight: 160 },
});
