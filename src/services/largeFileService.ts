import { Capacitor, registerPlugin } from '@capacitor/core';
import { exportMasterKeyRaw } from '../crypto/vaultCrypto';
import { cancelFilePickerCleanup } from './autoLockService';

export interface LargeFileProgress {
  op: 'encrypt' | 'decrypt' | 'export_backup' | 'import_backup' | 'rekey';
  id: string;
  name: string;
  bytesDone: number;
  bytesTotal: number;
  percent: number;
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
