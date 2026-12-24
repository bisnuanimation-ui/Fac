import {getApp, getApps, initializeApp} from 'firebase/app';
import {
  getAuth,
  GoogleAuthProvider,
  onAuthStateChanged,
  signInWithPopup,
  signOut,
  type User,
} from 'firebase/auth';
import {
  collection,
  deleteDoc,
  doc,
  getDocFromServer,
  getDocs,
  getFirestore,
  initializeFirestore,
  limit,
  orderBy,
  query,
  serverTimestamp,
  setDoc,
  type Firestore,
  type Timestamp,
} from 'firebase/firestore';
import firebaseConfig from '../firebase-applet-config.json';

const app = getApps().length > 0 ? getApp() : initializeApp(firebaseConfig);
function createFirestoreInstance(): Firestore {
  try {
    return initializeFirestore(
      app,
      {
        experimentalAutoDetectLongPolling: true,
        experimentalLongPollingOptions: {
          timeoutSeconds: 20,
        },
        ignoreUndefinedProperties: true,
      },
      firebaseConfig.firestoreDatabaseId,
    );
  } catch {
    return getFirestore(app, firebaseConfig.firestoreDatabaseId);
  }
}
export const db = createFirestoreInstance();
export const auth = getAuth(app);
export const googleProvider = new GoogleAuthProvider();
googleProvider.setCustomParameters({prompt: 'select_account'});

export const ADMIN_EMAIL = 'bisnuanimation@gmail.com';
export const ADMIN_SECRET_PIN = '152643';

export function isAdminPhoneNumber(phoneOrDigits: string | null | undefined): boolean {
  if (!phoneOrDigits) return false;
  const digits = phoneOrDigits.replace(/[^0-9]/g, '');
  return (
    digits === '01332756124' ||
    digits === '1332756124' ||
    digits === '8801332756124' ||
    digits === '88001332756124'
  );
}

export enum OperationType {
  CREATE = 'create',
  UPDATE = 'update',
  DELETE = 'delete',
  LIST = 'list',
  GET = 'get',
  WRITE = 'write',
}

export interface FirestoreErrorInfo {
  error: string;
  operationType: OperationType;
  path: string | null;
  authInfo: {
    userId?: string | null;
    email?: string | null;
    emailVerified?: boolean | null;
    isAnonymous?: boolean | null;
    tenantId?: string | null;
    providerInfo?: {
      providerId?: string | null;
      email?: string | null;
    }[];
  };
}

export function handleFirestoreError(
  error: unknown,
  operationType: OperationType,
  path: string | null,
): never {
  const errInfo: FirestoreErrorInfo = {
    error: error instanceof Error ? error.message : String(error),
    authInfo: {
      userId: auth.currentUser?.uid ?? null,
      email: auth.currentUser?.email ?? null,
      emailVerified: auth.currentUser?.emailVerified ?? null,
      isAnonymous: auth.currentUser?.isAnonymous ?? null,
      tenantId: auth.currentUser?.tenantId ?? null,
      providerInfo:
        auth.currentUser?.providerData?.map((provider) => ({
          providerId: provider.providerId,
          email: provider.email,
        })) || [],
    },
    operationType,
    path,
  };
  console.error('Firestore Error: ', JSON.stringify(errInfo));
  throw new Error(JSON.stringify(errInfo));
}

async function testConnection() {
  try {
    await getDocFromServer(doc(db, 'test', 'connection'));
  } catch (error) {
    if (error instanceof Error && error.message.includes('the client is offline')) {
      console.warn('Firestore connection could not be reached yet. Check network connectivity or Firebase configuration.');
    }
  }
}

if (typeof window !== 'undefined') {
  void testConnection();
}

export interface PhoneSignupRecord {
  id: string;
  fullPhone: string;
  countryCode: string;
  countryName: string;
  dialCode: string;
  nationalNumber: string;
  platform: 'web' | 'android';
  deviceLabel: string;
  createdAtMs: number;
}

const LOCAL_SIGNUP_CACHE_KEY = 'local_downloader_admin_signups_cache_v1';

export function getLocalSignupCache(): PhoneSignupRecord[] {
  try {
    const raw = window.localStorage.getItem(LOCAL_SIGNUP_CACHE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? (parsed as PhoneSignupRecord[]) : [];
  } catch {
    return [];
  }
}

function appendLocalSignupCache(record: PhoneSignupRecord) {
  try {
    const prev = getLocalSignupCache().filter((r) => r.fullPhone !== record.fullPhone);
    const next = [record, ...prev].slice(0, 200);
    window.localStorage.setItem(LOCAL_SIGNUP_CACHE_KEY, JSON.stringify(next));
  } catch {
    // Ignore storage quota issues
  }
}

export async function submitPhoneSignup(params: {
  countryCode: string;
  countryName: string;
  dialCode: string;
  nationalNumber: string;
  platform?: 'web' | 'android';
  deviceLabel?: string;
}): Promise<PhoneSignupRecord> {
  const cleanCountryCode = params.countryCode
    .toUpperCase()
    .replace(/[^A-Z]/g, '')
    .slice(0, 3)
    .padEnd(2, 'X');
  const cleanCountryName = params.countryName.trim().slice(0, 80) || 'International';
  const cleanDialDigits = params.dialCode.replace(/[^0-9-]/g, '').slice(0, 7) || '1';
  const cleanDialCode = `+${cleanDialDigits}`;
  const cleanNational = params.nationalNumber.replace(/[^0-9]/g, '').slice(0, 16);
  const fullPhoneDigits = `${cleanDialDigits.replace(/-/g, '')}${cleanNational}`.slice(0, 20);
  const fullPhone = `+${fullPhoneDigits}`;
  const deviceLabel = (
    params.deviceLabel ||
    (typeof navigator !== 'undefined' ? navigator.platform || 'Web Browser' : 'Web Browser')
  )
    .trim()
    .slice(0, 80);

  if (cleanNational.length < 4 || fullPhoneDigits.length < 5) {
    throw new Error('Please enter a valid mobile number (at least 4 digits).');
  }

  const signupId = `signup_${Date.now()}_${Math.random().toString(36).slice(2, 8).replace(/[^a-z0-9]/g, '')}`;
  const localRecord: PhoneSignupRecord = {
    id: signupId,
    fullPhone,
    countryCode: cleanCountryCode,
    countryName: cleanCountryName,
    dialCode: cleanDialCode,
    nationalNumber: cleanNational,
    platform: params.platform ?? 'web',
    deviceLabel,
    createdAtMs: Date.now(),
  };

  appendLocalSignupCache(localRecord);

  const docPath = 'phoneSignups';
  try {
    await setDoc(doc(db, docPath, signupId), {
      fullPhone,
      countryCode: cleanCountryCode,
      countryName: cleanCountryName,
      dialCode: cleanDialCode,
      nationalNumber: cleanNational,
      platform: params.platform ?? 'web',
      deviceLabel,
      createdAt: serverTimestamp(),
    });
  } catch (error) {
    handleFirestoreError(error, OperationType.CREATE, `${docPath}/${signupId}`);
  }

  return localRecord;
}

export function subscribeToAuth(cb: (user: User | null) => void) {
  return onAuthStateChanged(auth, cb);
}

export async function signInAdminWithGoogle(): Promise<User> {
  const result = await signInWithPopup(auth, googleProvider);
  return result.user;
}

export async function signOutAdmin(): Promise<void> {
  await signOut(auth);
}

export async function fetchAdminPhoneSignups(): Promise<PhoneSignupRecord[]> {
  if (!auth.currentUser) {
    return getLocalSignupCache();
  }
  const docPath = 'phoneSignups';
  try {
    const q = query(collection(db, docPath), orderBy('createdAt', 'desc'), limit(200));
    const snap = await getDocs(q);
    return snap.docs.map((d) => {
      const data = d.data() as {
        fullPhone?: string;
        countryCode?: string;
        countryName?: string;
        dialCode?: string;
        nationalNumber?: string;
        platform?: 'web' | 'android';
        deviceLabel?: string;
        createdAt?: Timestamp | null;
      };
      return {
        id: d.id,
        fullPhone: data.fullPhone || '',
        countryCode: data.countryCode || 'XX',
        countryName: data.countryName || '',
        dialCode: data.dialCode || '',
        nationalNumber: data.nationalNumber || '',
        platform: data.platform === 'android' ? 'android' : 'web',
        deviceLabel: data.deviceLabel || '',
        createdAtMs: data.createdAt?.toMillis?.() ?? Date.now(),
      };
    });
  } catch (error) {
    handleFirestoreError(error, OperationType.LIST, docPath);
  }
}

export async function deleteAdminPhoneSignup(signupId: string): Promise<void> {
  const docPath = `phoneSignups/${signupId}`;
  try {
    await deleteDoc(doc(db, 'phoneSignups', signupId));
  } catch (error) {
    handleFirestoreError(error, OperationType.DELETE, docPath);
  }
}
