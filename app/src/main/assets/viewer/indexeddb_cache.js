/**
 * Structured IndexedDB local persistence mirror inside the WebView origin.
 * Stores per-project camera state, zone layout snapshot, decimation settings,
 * and render mode so WebGL2 viewport state recovers cleanly across reloads.
 */

const DB_NAME = "editor3d_planos_indexeddb";
const DB_VERSION = 1;
const STORE_PROJECTS = "project_scenes";

let dbPromise = null;

function openDb() {
  if (dbPromise) return dbPromise;
  dbPromise = new Promise((resolve, reject) => {
    if (!window.indexedDB) {
      resolve(null);
      return;
    }
    const req = window.indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = (event) => {
      const db = event.target.result;
      if (!db.objectStoreNames.contains(STORE_PROJECTS)) {
        db.createObjectStore(STORE_PROJECTS, { keyPath: "projectId" });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  return dbPromise;
}

export async function saveSceneSnapshotToIndexedDB(projectId, snapshot) {
  try {
    const db = await openDb();
    if (!db || !projectId) return false;
    return await new Promise((resolve) => {
      const tx = db.transaction(STORE_PROJECTS, "readwrite");
      tx.objectStore(STORE_PROJECTS).put({
        projectId,
        savedAt: Date.now(),
        ...snapshot,
      });
      tx.oncomplete = () => resolve(true);
      tx.onerror = () => resolve(false);
    });
  } catch (_) {
    return false;
  }
}

export async function loadSceneSnapshotFromIndexedDB(projectId) {
  try {
    const db = await openDb();
    if (!db || !projectId) return null;
    return await new Promise((resolve) => {
      const tx = db.transaction(STORE_PROJECTS, "readonly");
      const req = tx.objectStore(STORE_PROJECTS).get(projectId);
      req.onsuccess = () => resolve(req.result || null);
      req.onerror = () => resolve(null);
    });
  } catch (_) {
    return null;
  }
}
