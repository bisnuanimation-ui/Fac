export interface VaultItemRecord {
  id: string;
  name: string;
  mimeType: string;
  kind: 'photo' | 'video';
  sizeBytes: number;
  addedAt: number;
  blob: Blob;
}

const DB_NAME = 'local_downloader_vault_db';
const STORE_NAME = 'vault_items';
const DB_VERSION = 1;

function openVaultDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_NAME)) {
        db.createObjectStore(STORE_NAME, {keyPath: 'id'});
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

export async function listVaultItems(): Promise<VaultItemRecord[]> {
  const db = await openVaultDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_NAME, 'readonly');
    const store = tx.objectStore(STORE_NAME);
    const req = store.getAll();
    req.onsuccess = () => {
      const list = ((req.result as VaultItemRecord[]) || []).sort(
        (a, b) => b.addedAt - a.addedAt,
      );
      resolve(list);
    };
    req.onerror = () => reject(req.error);
  });
}

export async function saveVaultItem(file: File): Promise<VaultItemRecord> {
  const mime = (file.type || '').toLowerCase();
  const kind: 'photo' | 'video' = mime.startsWith('image/') ? 'photo' : 'video';
  const record: VaultItemRecord = {
    id: `v_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    name: file.name,
    mimeType: mime || (kind === 'photo' ? 'image/jpeg' : 'video/mp4'),
    kind,
    sizeBytes: file.size,
    addedAt: Date.now(),
    blob: file,
  };
  const db = await openVaultDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_NAME, 'readwrite');
    tx.objectStore(STORE_NAME).put(record);
    tx.oncomplete = () => resolve(record);
    tx.onerror = () => reject(tx.error);
  });
}

export async function deleteVaultItem(id: string): Promise<void> {
  const db = await openVaultDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_NAME, 'readwrite');
    tx.objectStore(STORE_NAME).delete(id);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
}
