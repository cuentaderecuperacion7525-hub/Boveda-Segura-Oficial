import { Capacitor, registerPlugin } from '@capacitor/core';
import { exportMasterKeyRaw } from '../crypto/vaultCrypto';
import { cancelFilePickerCleanup } from './autoLockService';

export interface LargeFileProgress {
  op: 'encrypt' | 'decrypt' | 'export_backup' | 'import_backup' | 'rekey' | 'unified_export' | 'unified_inspect' | 'unified_import';
  id: string;
  name: string;
  bytesDone: number;
  bytesTotal: number;
  percent: number;
}

export type UnifiedBackupFormat =
  | 'unified_bvbk'
  | 'legacy_json'
  | 'legacy_bovedafile_v1'
  | 'legacy_bovedafile_v2';

export interface UnifiedBackupInspectResult {
  format: UnifiedBackupFormat;
  sessionId: string;
  fileName: string;
  totalSize: number;
  jsonSize: number;
  largeFilesCount: number;
}

export interface LargeFileEncryptResult {
  id: string;
  fileName: string;
  name: string;
  mimeType: string;
  size: number;
  encryptedSize: number;
  timestamp: number;
  album: string;
  category: string;
  canDeleteOriginal?: boolean;
}

interface VaultLargeFilePluginInterface {
  pickAndEncryptFile(options: {
    keyBase64: string;
    album?: string;
    category?: string;
  }): Promise<LargeFileEncryptResult>;
  exportEncryptedBackup(options: {
    fileName: string;
    originalName: string;
    keyBase64: string;
    backupPassword: string;
  }): Promise<{ success: boolean; exportedName: string; bytes: number; formatVersion?: number }>;
  importEncryptedBackup(options: {
    keyBase64: string;
    backupPassword?: string;
  }): Promise<LargeFileEncryptResult>;
  decryptAndExportOriginal(options: {
    fileName: string;
    originalName: string;
    mimeType: string;
    keyBase64: string;
  }): Promise<{ success: boolean; exportedName: string; bytes: number }>;
  reencryptAllLargeFiles(options: {
    oldKeyBase64: string;
    newKeyBase64: string;
  }): Promise<{ reencrypted: number; failed: number; total: number }>;
  deleteLargeFiles(options: { fileNames: string[] }): Promise<{ deleted: number }>;
  requestNativeDeleteOriginal(options: {
    id: string;
    filename?: string;
    size?: number;
  }): Promise<{ requested: boolean; deleted?: boolean; method?: string; reason?: string }>;
  deleteOriginalPickedFile(options: { id: string }): Promise<{ deleted: boolean; reason?: string }>;
  clearPendingOriginalUri(options: { id: string }): Promise<{ cleared: boolean }>;
  clearAllLargeFiles(): Promise<{ deleted: number }>;
  getLargeFileInfo(options: { fileName: string }): Promise<{ exists: boolean; encryptedSize: number }>;
  appendUnifiedBackupJsonChunk(options: {
    sessionKey: string;
    chunk: string;
    isFirst: boolean;
  }): Promise<{ success: boolean }>;
  finalizeUnifiedBackup(options: {
    sessionKey: string;
    filename: string;
    largeFileNames?: string[];
  }): Promise<{ success: boolean; filename: string; path: string; bytes: number; largeFilesCount: number }>;
  pickAndInspectUnifiedBackup(): Promise<UnifiedBackupInspectResult>;
  readRestoredJsonChunk(options: {
    sessionId: string;
    offset: number;
    length: number;
  }): Promise<{ chunkBase64: string; bytesRead: number }>;
  restoreUnifiedLargeFiles(options: {
    sessionId: string;
  }): Promise<{ success: boolean; restoredCount: number; restoredFiles: string[] }>;
  importLegacyBovedafileFromSession(options: {
    sessionId: string;
    keyBase64: string;
    backupPassword?: string;
  }): Promise<LargeFileEncryptResult>;
  cleanupUnifiedRestoreSession(options: { sessionId: string }): Promise<{ cleaned: boolean }>;
  addListener(
    eventName: 'largeFileProgress',
    listenerFunc: (data: LargeFileProgress) => void
  ): Promise<{ remove: () => Promise<void> }>;
}

const VaultLargeFile = registerPlugin<VaultLargeFilePluginInterface>('VaultLargeFile');

export function isNativeLargeFileSupported(): boolean {
  return Capacitor.isNativePlatform();
}

function arrayBufferToBase64(buf: ArrayBuffer): string {
  const bytes = new Uint8Array(buf);
  let binary = '';
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary);
}

async function getKeyBase64(masterKey: CryptoKey): Promise<string> {
  const raw = await exportMasterKeyRaw(masterKey);
  return arrayBufferToBase64(raw);
}

function beginNativePicker() {
  try {
    cancelFilePickerCleanup();
    (window as any).__isPickingFile = true;
    (window as any).__isProcessingBackup = true;
    (window as any).__filePickingStartTime = Date.now();
  } catch {}
}

function endNativePicker() {
  try {
    setTimeout(() => {
      (window as any).__isPickingFile = false;
      (window as any).__isProcessingBackup = false;
    }, 1000);
  } catch {}
}

export async function addLargeFileProgressListener(
  callback: (data: LargeFileProgress) => void
): Promise<() => void> {
  if (!isNativeLargeFileSupported()) return () => {};
  try {
    const handle = await VaultLargeFile.addListener('largeFileProgress', callback);
    return () => {
      handle.remove().catch(() => {});
    };
  } catch {
    return () => {};
  }
}

export async function pickAndEncryptLargeFile(
  masterKey: CryptoKey,
  options?: { album?: string; category?: string }
): Promise<LargeFileEncryptResult | null> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('El cifrado por partes de archivos gigantes está disponible en la app Android.');
  }
  const keyBase64 = await getKeyBase64(masterKey);
  beginNativePicker();
  try {
    return await VaultLargeFile.pickAndEncryptFile({
      keyBase64,
      album: options?.album || 'General',
      category: options?.category || 'other',
    });
  } catch (err: any) {
    if (String(err?.message || err).includes('CANCELLED')) {
      return null;
    }
    throw err;
  } finally {
    endNativePicker();
  }
}

export async function exportLargeFileEncryptedBackup(
  nativeFileName: string,
  originalName: string,
  masterKey: CryptoKey,
  backupPassword: string
): Promise<{ success: boolean; exportedName: string; bytes: number; formatVersion?: number } | null> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('La exportación por partes está disponible en la app Android.');
  }
  if (!backupPassword || backupPassword.length < 4) {
    throw new Error('La contraseña del respaldo debe tener al menos 4 caracteres.');
  }
  const keyBase64 = await getKeyBase64(masterKey);
  beginNativePicker();
  try {
    return await VaultLargeFile.exportEncryptedBackup({
      fileName: nativeFileName,
      originalName,
      keyBase64,
      backupPassword,
    });
  } catch (err: any) {
    if (String(err?.message || err).includes('CANCELLED')) {
      return null;
    }
    throw err;
  } finally {
    endNativePicker();
  }
}

export async function importLargeFileEncryptedBackup(
  masterKey: CryptoKey,
  backupPassword?: string
): Promise<LargeFileEncryptResult | null> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('La importación de respaldos .bovedafile está disponible en la app Android.');
  }
  const keyBase64 = await getKeyBase64(masterKey);
  beginNativePicker();
  try {
    return await VaultLargeFile.importEncryptedBackup({
      keyBase64,
      backupPassword: backupPassword || '',
    });
  } catch (err: any) {
    const msg = String(err?.message || err);
    if (msg.includes('CANCELLED')) {
      return null;
    }
    if (msg.includes('PASSWORD_REQUIRED')) {
      throw new Error('Este respaldo requiere la contraseña/PIN que le asignaste al exportarlo.');
    }
    if (msg.includes('WRONG_PASSWORD')) {
      throw new Error('Contraseña incorrecta para este respaldo .bovedafile.');
    }
    throw err;
  } finally {
    endNativePicker();
  }
}

export async function decryptAndExportLargeFile(
  nativeFileName: string,
  originalName: string,
  mimeType: string,
  masterKey: CryptoKey
): Promise<{ success: boolean; exportedName: string; bytes: number } | null> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('La descarga por partes está disponible en la app Android.');
  }
  const keyBase64 = await getKeyBase64(masterKey);
  beginNativePicker();
  try {
    return await VaultLargeFile.decryptAndExportOriginal({
      fileName: nativeFileName,
      originalName,
      mimeType,
      keyBase64,
    });
  } catch (err: any) {
    if (String(err?.message || err).includes('CANCELLED')) {
      return null;
    }
    throw err;
  } finally {
    endNativePicker();
  }
}

export async function deleteNativeLargeFiles(fileNames: string[]): Promise<void> {
  if (!isNativeLargeFileSupported() || !fileNames || fileNames.length === 0) return;
  try {
    await VaultLargeFile.deleteLargeFiles({ fileNames });
  } catch (err) {
    console.warn('Error deleting native large files:', err);
  }
}

export async function reencryptAllNativeLargeFiles(
  oldMasterKey: CryptoKey,
  newMasterKey: CryptoKey
): Promise<{ reencrypted: number; failed: number; total: number }> {
  if (!isNativeLargeFileSupported()) {
    return { reencrypted: 0, failed: 0, total: 0 };
  }
  const [oldKeyBase64, newKeyBase64] = await Promise.all([
    getKeyBase64(oldMasterKey),
    getKeyBase64(newMasterKey),
  ]);
  (window as any).__isProcessingBackup = true;
  try {
    return await VaultLargeFile.reencryptAllLargeFiles({
      oldKeyBase64,
      newKeyBase64,
    });
  } finally {
    setTimeout(() => {
      (window as any).__isProcessingBackup = false;
    }, 600);
  }
}

export async function requestNativeDeleteOriginalLargeFile(
  id: string,
  filename?: string,
  size?: number
): Promise<{ requested: boolean; deleted?: boolean; method?: string; reason?: string }> {
  if (!isNativeLargeFileSupported() || !id) {
    return { requested: false, reason: 'UNSUPPORTED' };
  }
  beginNativePicker();
  try {
    return await VaultLargeFile.requestNativeDeleteOriginal({ id, filename, size });
  } catch (err) {
    console.warn('Error requesting native MediaStore delete dialog:', err);
    return { requested: false, reason: 'FAILED' };
  } finally {
    endNativePicker();
  }
}

export async function deleteOriginalLargeFile(
  id: string
): Promise<{ deleted: boolean; reason?: string }> {
  if (!isNativeLargeFileSupported() || !id) {
    return { deleted: false, reason: 'UNSUPPORTED' };
  }
  try {
    return await VaultLargeFile.deleteOriginalPickedFile({ id });
  } catch (err) {
    console.warn('Error deleting original large file from device:', err);
    return { deleted: false, reason: 'PROVIDER_DENIED' };
  }
}

export async function discardOriginalLargeFileRef(id: string): Promise<void> {
  if (!isNativeLargeFileSupported() || !id) return;
  try {
    await VaultLargeFile.clearPendingOriginalUri({ id });
  } catch {}
}

export async function clearAllNativeLargeFiles(): Promise<void> {
  if (!isNativeLargeFileSupported()) return;
  try {
    await VaultLargeFile.clearAllLargeFiles();
  } catch (err) {
    console.warn('Error clearing native large files:', err);
  }
}

function base64ToUint8Array(base64: string): Uint8Array {
  const binary = atob(base64);
  const len = binary.length;
  const out = new Uint8Array(len);
  for (let i = 0; i < len; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

export async function exportUnifiedBackupWithNative(
  backupBlob: Blob,
  largeFileNames: string[],
  filename: string,
  onProgress?: (percent: number, phaseText?: string) => void
): Promise<{ success: boolean; filename: string; path: string; bytes: number; largeFilesCount: number }> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('La exportación unificada está disponible en la app Android.');
  }

  const sessionKey = `unified_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
  const chunkSize = 512 * 1024;
  const totalJsonSize = backupBlob.size;

  (window as any).__isProcessingBackup = true;
  let removeListener: (() => void) | null = null;
  try {
    if (onProgress) {
      removeListener = await addLargeFileProgressListener((p) => {
        if (p.op === 'unified_export') {
          const mappedPct = Math.min(99, 45 + Math.round((p.percent || 0) * 0.54));
          onProgress(mappedPct, `Empaquetando copia en Descargas (${p.percent || 0}%)...`);
        }
      });
    }

    let offset = 0;
    let isFirst = true;
    while (offset < totalJsonSize || isFirst) {
      const nextOffset = Math.min(offset + chunkSize, totalJsonSize);
      const buf = totalJsonSize > 0 ? await backupBlob.slice(offset, nextOffset).arrayBuffer() : new ArrayBuffer(0);
      const chunkB64 = buf.byteLength > 0 ? arrayBufferToBase64(buf) : '';
      await VaultLargeFile.appendUnifiedBackupJsonChunk({
        sessionKey,
        chunk: chunkB64,
        isFirst,
      });
      isFirst = false;
      offset = nextOffset;
      if (onProgress && totalJsonSize > 0) {
        const prepPct = Math.min(45, Math.round((offset / totalJsonSize) * 45));
        onProgress(prepPct, `Preparando copia de seguridad (${Math.round((offset / totalJsonSize) * 100)}%)...`);
      }
      if (offset >= totalJsonSize) break;
    }

    const res = await VaultLargeFile.finalizeUnifiedBackup({
      sessionKey,
      filename,
      largeFileNames,
    });
    if (onProgress) onProgress(100, '¡Copia de seguridad guardada!');
    return res;
  } finally {
    if (removeListener) removeListener();
    setTimeout(() => {
      (window as any).__isProcessingBackup = false;
    }, 800);
  }
}

export async function pickAndInspectUnifiedBackup(): Promise<UnifiedBackupInspectResult | null> {
  if (!isNativeLargeFileSupported()) {
    return null;
  }
  beginNativePicker();
  try {
    return await VaultLargeFile.pickAndInspectUnifiedBackup();
  } catch (err: any) {
    if (String(err?.message || err).includes('CANCELLED')) {
      return null;
    }
    throw err;
  } finally {
    endNativePicker();
  }
}

export interface NativeJsonBlobAdapter {
  size: number;
  slice: (start?: number, end?: number) => {
    arrayBuffer: () => Promise<ArrayBuffer>;
    text: () => Promise<string>;
  };
}

export function createNativeJsonBlobAdapter(sessionId: string, jsonSize: number): NativeJsonBlobAdapter {
  const utf8Decoder = new TextDecoder('utf-8');
  return {
    size: jsonSize,
    slice(start = 0, end = jsonSize) {
      const safeStart = Math.max(0, Math.min(start, jsonSize));
      const safeEnd = Math.max(safeStart, Math.min(end, jsonSize));
      const totalRequested = safeEnd - safeStart;
      return {
        async arrayBuffer(): Promise<ArrayBuffer> {
          if (totalRequested <= 0) return new ArrayBuffer(0);
          const result = new Uint8Array(totalRequested);
          let written = 0;
          while (written < totalRequested) {
            const toRead = Math.min(4 * 1024 * 1024, totalRequested - written);
            const res = await VaultLargeFile.readRestoredJsonChunk({
              sessionId,
              offset: safeStart + written,
              length: toRead,
            });
            if (!res.chunkBase64 || res.bytesRead <= 0) break;
            const decoded = base64ToUint8Array(res.chunkBase64);
            const copyLen = Math.min(decoded.length, totalRequested - written);
            result.set(decoded.subarray(0, copyLen), written);
            written += copyLen;
            if (copyLen < toRead) break;
          }
          return written === totalRequested ? result.buffer : result.slice(0, written).buffer;
        },
        async text(): Promise<string> {
          const buf = await this.arrayBuffer();
          return utf8Decoder.decode(buf);
        },
      };
    },
  };
}

export async function restoreUnifiedLargeFiles(
  sessionId: string
): Promise<{ success: boolean; restoredCount: number; restoredFiles: string[] }> {
  if (!isNativeLargeFileSupported()) {
    return { success: true, restoredCount: 0, restoredFiles: [] };
  }
  (window as any).__isProcessingBackup = true;
  try {
    return await VaultLargeFile.restoreUnifiedLargeFiles({ sessionId });
  } finally {
    setTimeout(() => {
      (window as any).__isProcessingBackup = false;
    }, 600);
  }
}

export async function importLegacyBovedafileFromSession(
  sessionId: string,
  masterKey: CryptoKey,
  backupPassword?: string
): Promise<LargeFileEncryptResult> {
  if (!isNativeLargeFileSupported()) {
    throw new Error('La importación de respaldos .bovedafile está disponible en la app Android.');
  }
  const keyBase64 = await getKeyBase64(masterKey);
  (window as any).__isProcessingBackup = true;
  try {
    return await VaultLargeFile.importLegacyBovedafileFromSession({
      sessionId,
      keyBase64,
      backupPassword: backupPassword || '',
    });
  } catch (err: any) {
    const msg = String(err?.message || err);
    if (msg.includes('PASSWORD_REQUIRED')) {
      throw new Error('Este respaldo requiere la contraseña/PIN que le asignaste al exportarlo.');
    }
    if (msg.includes('WRONG_PASSWORD')) {
      throw new Error('Contraseña incorrecta para este respaldo .bovedafile.');
    }
    throw err;
  } finally {
    setTimeout(() => {
      (window as any).__isProcessingBackup = false;
    }, 600);
  }
}

export async function cleanupUnifiedRestoreSession(sessionId?: string | null): Promise<void> {
  if (!isNativeLargeFileSupported() || !sessionId) return;
  try {
    await VaultLargeFile.cleanupUnifiedRestoreSession({ sessionId });
  } catch {}
}

