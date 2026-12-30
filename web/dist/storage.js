/** Local-first persistence. Every multi-store change commits as one transaction. */
export const STORE_NAMES = Object.freeze(['meetings', 'talks', 'slides', 'recordings', 'videos', 'chunks', 'marks', 'transcripts']);
const DB_NAME = 'meeting-capture-v1';
let connectionPromise;

function validStore(name) {
  if (!STORE_NAMES.includes(name)) throw new TypeError(`未知数据表：${name}`);
  return name;
}

function validId(id) {
  if (typeof id !== 'string' || !id || id.length > 256) throw new TypeError('记录 ID 无效');
  return id;
}

function validRecord(record) {
  if (!record || typeof record !== 'object' || Array.isArray(record)) throw new TypeError('记录格式无效');
  validId(record.id);
  return record;
}

async function init() {
  if (!globalThis.indexedDB) throw new Error('当前浏览器不支持本地数据库，请使用安卓 Chrome 或 Edge。');
  if (!connectionPromise) {
    connectionPromise = new Promise((resolve, reject) => {
      let failed = false;
      const request = indexedDB.open(DB_NAME, 3);
      request.onupgradeneeded = () => {
        const connection = request.result;
        for (const name of STORE_NAMES) {
          if (connection.objectStoreNames.contains(name)) continue;
          const store = connection.createObjectStore(name, { keyPath: 'id' });
          if (name !== 'meetings' && name !== 'chunks') store.createIndex('meetingId', 'meetingId', { unique: false });
          if (['slides', 'recordings', 'videos', 'marks', 'transcripts'].includes(name)) store.createIndex('talkId', 'talkId', { unique: false });
          if (name === 'chunks') store.createIndex('recordingId', 'recordingId', { unique: false });
        }
      };
      request.onerror = () => { failed = true; reject(request.error || new Error('无法打开本地数据库')); };
      request.onblocked = () => { failed = true; reject(new Error('数据库更新被其他页面占用，请关闭旧页面后重试。')); };
      request.onsuccess = () => {
        const connection = request.result;
        if (failed) { connection.close(); return; }
        connection.onversionchange = () => { connection.close(); connectionPromise = undefined; };
        connection.onclose = () => { connectionPromise = undefined; };
        resolve(connection);
      };
    }).catch(error => { connectionPromise = undefined; throw error; });
  }
  return connectionPromise;
}

async function read(storeName, method, id) {
  validStore(storeName);
  if (method === 'get') validId(id);
  const connection = await init();
  return new Promise((resolve, reject) => {
    const transaction = connection.transaction(storeName, 'readonly');
    const request = transaction.objectStore(storeName)[method](...(method === 'get' ? [id] : []));
    let result;
    request.onsuccess = () => { result = request.result; };
    transaction.oncomplete = () => resolve(result);
    transaction.onabort = () => reject(transaction.error || request.error || new Error('读取本地数据失败'));
    transaction.onerror = () => {}; // onabort reports the original transaction failure.
  });
}

async function batch(operations) {
  if (!Array.isArray(operations)) throw new TypeError('批量操作必须是数组');
  for (const operation of operations) {
    if (!operation || typeof operation !== 'object') throw new TypeError('批量操作格式无效');
    validStore(operation.store);
    if (operation.type === 'put') validRecord(operation.value);
    else if (operation.type === 'delete') validId(operation.id);
    else throw new TypeError('不支持的批量操作');
  }
  if (!operations.length) return;
  const connection = await init();
  const names = [...new Set(operations.map(operation => operation.store))];
  return new Promise((resolve, reject) => {
    const transaction = connection.transaction(names, 'readwrite');
    transaction.oncomplete = () => resolve();
    transaction.onabort = () => reject(transaction.error || new Error('保存失败，所有更改已回滚。'));
    transaction.onerror = () => {};
    try {
      for (const operation of operations) {
        const store = transaction.objectStore(operation.store);
        if (operation.type === 'put') store.put(operation.value);
        else store.delete(operation.id);
      }
    } catch (error) {
      transaction.abort();
      reject(error);
    }
  });
}

export const db = {
  init,
  all: store => read(store, 'getAll'),
  get: (store, id) => read(store, 'get', id),
  async put(store, object) { await batch([{ type: 'put', store, value: object }]); return object; },
  remove: (store, id) => batch([{ type: 'delete', store, id }]),
  batch,
};
