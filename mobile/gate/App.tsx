import {
  getAuth, onAuthStateChanged, signInWithPhoneNumber, signOut, type User, type ConfirmationResult,
} from '@react-native-firebase/auth';
import NetInfo from '@react-native-community/netinfo';
import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, AppState, Button, FlatList, SafeAreaView, StyleSheet, Text, TextInput, View } from 'react-native';
import { gateApi, type EntryPoint } from './src/api';
import { categories, refreshUnits, synchronize, type Category, type Unit, type Visit } from './src/protocol';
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
  const [shiftId, setShiftId] = useState<string>();
  const [entryPoints, setEntryPoints] = useState<EntryPoint[]>();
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
      const saved = await opened.shift();
      if (!active) {
        await opened.close();
        return;
      }
      setStore({ store: opened, guardId: session.guardId, device });
      if (saved?.guardId === session.guardId) setShiftId(saved.id);
      const network = await NetInfo.fetch();
      if (network.isConnected && network.isInternetReachable !== false) {
        const api = gateApi(user, device);
        if (saved) {
          const shift = await api.startShift(saved.entryPointId);
          await opened.setShift({ ...shift, guardId: session.guardId });
          if (active) setShiftId(shift.id);
        } else {
          const entrances = await api.entryPoints();
          if (active) setEntryPoints(entrances);
        }
      }
    })().catch(() => {
      if (active) setError('Gate setup failed. Connect and check that your account is approved.');
    });
    return () => {
      active = false;
      void opened?.close();
    };
  }, [user]);
  async function beginShift(entryPointId?: string) {
    if (!store) return;
    try {
      const shift = await gateApi(user, store.device).startShift(entryPointId);
      await store.store.setShift({ ...shift, guardId: store.guardId });
      setShiftId(shift.id);
      setError('');
    } catch {
      setError('Could not start the shift. Check your connection and sign in again if needed.');
    }
  }

  async function signOutOfShift() {
    if (store && shiftId) {
      await gateApi(user, store.device).endShift(shiftId);
      // Keep the tablet entrance for the next guard. No user stays signed in on this tablet.
    }
    await signOut(getAuth());
  }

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
            { text: 'Sign out', onPress: () => { void signOutOfShift().catch(() => setError('Could not sign out.')); } },
          ]);
          return;
        }
      }
      await signOutOfShift();
    } catch {
      setError('Could not sign out.');
    }
  }

  return <>
    <Button title="Sign out" onPress={() => void endShift()} disabled={!store && !resident && !error} />
    {error && <Text accessibilityLiveRegion="polite">{error}</Text>}
    {store && shiftId ? <GuardDesk user={user} store={store.store} guardId={store.guardId} device={store.device} /> :
      store ? <View>
        <Text style={styles.heading}>Start a guard shift</Text>
        {entryPoints?.map(entry => <Button key={entry.id} title={entry.name} onPress={() => void beginShift(entry.id)} />)}
        {(!entryPoints || !entryPoints.length) && <Button title="Start shift" onPress={() => void beginShift()} />}
      </View> : resident ? <ResidentDesk user={user} /> :
      <Text accessibilityLiveRegion="polite">{!error && 'Loading your society…'}</Text>}
  </>;
}

function GuardDesk({ user, store, guardId, device }: {
  user: User; store: Store; guardId: string; device: { tenantId: string; id: string; secret: string };
}) {
  const api = useMemo(() => gateApi(user, device, time => store.expirePersonalData(time)), [user, device, store]);
  const [search, setSearch] = useState('');
  const [units, setUnits] = useState<Unit[]>([]);
  const [unit, setUnit] = useState<Unit>();
  const [directoryRevision, setDirectoryRevision] = useState(0);
  const [name, setName] = useState('');
  const [category, setCategory] = useState<Category>('GUEST');
  const [overrideVisit, setOverrideVisit] = useState<string>();
  const [reason, setReason] = useState('');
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
        await store.setRetentionDays((await api.retention()).retentionDays);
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
        void store.visits().then(rows => { if (active) setVisits(rows); }).catch(() => {});
        syncing = false;
      }
    }
    void store.visits().then(rows => { if (active) setVisits(rows); }).catch(() => {});
    const unsubscribe = NetInfo.addEventListener(state => {
      if (state.isConnected && state.isInternetReachable !== false) void sync();
      else setSyncStatus('Offline. Local check-in is available.');
    });
    const timer = setInterval(() => void sync(), 15000);
    const foreground = AppState.addEventListener('change', state => {
      if (state === 'active') void sync();
      else setVisits([]);
    });
    return () => {
      active = false;
      unsubscribe();
      foreground.remove();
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
      await store.checkIn(unit.unitId, name.trim(), guardId, category);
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

  async function fallback(visitId: string, decision: 'APPROVED' | 'DENIED') {
    const code = reason.trim().toUpperCase();
    if (!/^[A-Z][A-Z0-9_]{0,63}$/.test(code)) {
      setStatus('Enter a reason code using letters, numbers, or underscores.');
      return;
    }
    try {
      await store.merge([await api.fallback(visitId, decision, code)], false);
      setVisits(await store.visits());
      setOverrideVisit(undefined);
      setReason('');
    } catch {
      setStatus('Could not record the decision. Connect and check the society’s fallback policy.');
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
    <Text>Visitor category: {category.replaceAll('_', ' ')}</Text>
    <View style={styles.categories}>
      {categories.map(item => <Button key={item} title={item.replaceAll('_', ' ')}
        disabled={item === category} onPress={() => setCategory(item)} />)}
    </View>
    <Button title="Save check-in" onPress={save} />
    <Text accessibilityLiveRegion="polite">{status}</Text>
    <Text accessibilityLiveRegion="polite">{syncStatus}</Text>
    <FlatList data={visits} keyExtractor={visit => visit.visitId} renderItem={({ item }) =>
      <View style={styles.row}>
        <Text>{item.visitorName ?? 'Visitor details expired'} · {item.rejected ? 'Needs review' : item.decision}</Text>
        {item.rejected && item.visitorName !== null && <Button title="Review and retry" onPress={() => void confirmRetry(item)} />}
        {item.decision === 'APPROVED' && <Button title="Record exit" onPress={() => {
          void api.exit(item.visitId).then(row => store.merge([row], false)).then(() => store.visits()).then(setVisits)
            .catch(() => setStatus('Connect to record the exit.'));
        }} />}
        {item.decision === 'TIMED_OUT' && <Button title="Record fallback decision" onPress={() => setOverrideVisit(item.visitId)} />}
        {overrideVisit === item.visitId && <>
          <TextInput style={styles.input} placeholder="Reason code" value={reason} onChangeText={setReason} />
          <Button title="Admit with reason" onPress={() => void fallback(item.visitId, 'APPROVED')} />
          <Button title="Deny with reason" onPress={() => void fallback(item.visitId, 'DENIED')} />
        </>}
      </View>} />
  </>;
}

function ResidentDesk({ user }: { user: User }) {
  const api = useMemo(() => gateApi(user), [user]);
  const [visits, setVisits] = useState<Awaited<ReturnType<typeof api.pending>>>([]);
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
  categories: { flexDirection: 'row', flexWrap: 'wrap', gap: 4 },
  unitPicker: { maxHeight: 160 },
});
