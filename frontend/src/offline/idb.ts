/** A tiny promise wrapper over IndexedDB: a few key-value stores, no query layer. */

const DB_NAME = "lantern-offline";
const STORES = ["meta", "cards", "manifests", "events"] as const;
export type StoreName = (typeof STORES)[number];

let opened: Promise<IDBDatabase> | null = null;

function open(): Promise<IDBDatabase> {
  opened ??= new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      for (const name of STORES) if (!req.result.objectStoreNames.contains(name)) req.result.createObjectStore(name);
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => {
      opened = null;
      reject(req.error);
    };
  });
  return opened;
}

async function run<T>(store: StoreName, mode: IDBTransactionMode, work: (s: IDBObjectStore) => IDBRequest | void): Promise<T> {
  const db = await open();
  return new Promise<T>((resolve, reject) => {
    const tx = db.transaction(store, mode);
    const req = work(tx.objectStore(store));
    tx.oncomplete = () => resolve((req ? req.result : undefined) as T);
    tx.onerror = () => reject(tx.error);
    tx.onabort = () => reject(tx.error);
  });
}

export const idbGet = <T>(store: StoreName, key: string) => run<T | undefined>(store, "readonly", (s) => s.get(key));
export const idbPut = (store: StoreName, key: string, value: unknown) => run<void>(store, "readwrite", (s) => void s.put(value, key));
export const idbDelete = (store: StoreName, key: string) => run<void>(store, "readwrite", (s) => void s.delete(key));

/** Every value whose key starts with `prefix`. */
export async function idbList<T>(store: StoreName, prefix: string): Promise<{ key: string; value: T }[]> {
  const db = await open();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(store, "readonly");
    const out: { key: string; value: T }[] = [];
    const req = tx.objectStore(store).openCursor(IDBKeyRange.bound(prefix, prefix + "\uffff"));
    req.onsuccess = () => {
      const cursor = req.result;
      if (!cursor) return;
      out.push({ key: String(cursor.key), value: cursor.value as T });
      cursor.continue();
    };
    tx.oncomplete = () => resolve(out);
    tx.onerror = () => reject(tx.error);
  });
}
