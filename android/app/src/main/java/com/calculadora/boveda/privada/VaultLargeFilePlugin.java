package com.calculadora.boveda.privada;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * Plugin nativo independiente para cifrar, descifrar, respaldar y restaurar archivos
 * grandes (2.6 GB o más) mediante streaming AES-256-GCM por bloques de 1 MB.
 *
 * Formatos:
 * - BVDF v1 (interno de la bóveda): cifrado con la clave maestra activa.
 * - BVDF v2 (respaldo portátil .bovedafile): 100% independiente, cifrado con
 *   PBKDF2-HMAC-SHA256 (100,000 iteraciones) + salt propio en cabecera.
 * Nunca carga el archivo completo en la memoria RAM ni en IndexedDB.
 */
@CapacitorPlugin(name = "VaultLargeFile")
public class VaultLargeFilePlugin extends Plugin {
    private static final String STORAGE_DIR_NAME = "vault_large_files";
    private static final byte[] MAGIC_HEADER = new byte[] { 'B', 'V', 'D', 'F', 1 };
    private static final byte[] MAGIC_HEADER_V2 = new byte[] { 'B', 'V', 'D', 'F', 2 };
    private static final byte[] META_AAD = "BVDF1-META".getBytes(StandardCharsets.UTF_8);
    private static final byte[] META_AAD_V2 = "BVDF2-META".getBytes(StandardCharsets.UTF_8);
    private static final int DEFAULT_CHUNK_SIZE = 1024 * 1024; // 1 MB por bloque
    private static final int DEFAULT_PBKDF2_ITERATIONS = 100000;
    private static final int MIN_PBKDF2_ITERATIONS = 10000;
    private static final int MAX_PBKDF2_ITERATIONS = 1000000;
    private static final int SALT_LEN = 16;
    private static final int GCM_TAG_BITS = 128;
    private static final int NONCE_LEN = 12;
    private static final long PROGRESS_THROTTLE_MS = 140L;
    private static final String BACKUP_EXT = ".bovedafile";
    private static final byte[] UNIFIED_MAGIC = new byte[] { 'B', 'V', 'B', 'K', 1 };

    private static class UnifiedRestoreSession {
        final Uri uri;
        final String fileName;
        final long totalSize;
        final String format;
        final long jsonLength;
        final int largeFilesCount;

        UnifiedRestoreSession(Uri uri, String fileName, long totalSize, String format, long jsonLength, int largeFilesCount) {
            this.uri = uri;
            this.fileName = fileName;
            this.totalSize = totalSize;
            this.format = format;
            this.jsonLength = jsonLength;
            this.largeFilesCount = largeFilesCount;
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Uri> pendingOriginalUris = new ConcurrentHashMap<>();
    private final Map<String, UnifiedRestoreSession> unifiedRestoreSessions = new ConcurrentHashMap<>();

    private File getStorageDir() {
        File dir = new File(getContext().getFilesDir(), STORAGE_DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private String sanitizeFileName(String name) {
        if (name == null) return null;
        String base = new File(name).getName().trim();
        if (base.isEmpty() || base.contains("..") || !base.endsWith(BACKUP_EXT)) {
            return null;
        }
        if (!base.matches("[A-Za-z0-9._-]+")) {
            return null;
        }
        return base;
    }

    private SecretKeySpec decodeKey(String keyBase64) throws Exception {
        if (keyBase64 == null || keyBase64.trim().isEmpty()) {
            throw new IllegalArgumentException("Falta la clave maestra de la bóveda.");
        }
        byte[] raw = Base64.decode(keyBase64.trim(), Base64.DEFAULT);
        if (raw.length != 32) {
            throw new IllegalArgumentException("La clave maestra debe ser de 256 bits.");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /**
     * PBKDF2-HMAC-SHA256 (RFC 2898) de 256 bits compatible desde Android API 24 (7.0+).
     */
    private SecretKeySpec deriveKeyPbkdf2HmacSha256(String password, byte[] salt, int iterations) throws Exception {
        byte[] passBytes = password.getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(passBytes, "HmacSHA256"));

        byte[] saltPlusIndex = new byte[salt.length + 4];
        System.arraycopy(salt, 0, saltPlusIndex, 0, salt.length);
        saltPlusIndex[salt.length] = 0;
        saltPlusIndex[salt.length + 1] = 0;
        saltPlusIndex[salt.length + 2] = 0;
        saltPlusIndex[salt.length + 3] = 1; // bloque 1 (32 bytes = 256 bits)

        byte[] u = mac.doFinal(saltPlusIndex);
        byte[] result = Arrays.copyOf(u, u.length);
        for (int i = 1; i < iterations; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < result.length; j++) {
                result[j] ^= u[j];
            }
        }
        Arrays.fill(passBytes, (byte) 0);
        Arrays.fill(u, (byte) 0);
        SecretKeySpec spec = new SecretKeySpec(result, "AES");
        Arrays.fill(result, (byte) 0);
        return spec;
    }

    private byte[] deriveNonce(byte[] baseNonce, long blockIndex) {
        byte[] nonce = Arrays.copyOf(baseNonce, NONCE_LEN);
        for (int i = 0; i < 8; i++) {
            nonce[NONCE_LEN - 1 - i] ^= (byte) ((blockIndex >>> (8 * i)) & 0xFF);
        }
        return nonce;
    }

    private byte[] buildChunkAad(long chunkIndex, boolean isFinal) {
        ByteBuffer buf = ByteBuffer.allocate(9);
        buf.putLong(chunkIndex);
        buf.put((byte) (isFinal ? 1 : 0));
        return buf.array();
    }

    private int readUpTo(InputStream in, byte[] buffer, int offset, int maxLen) throws Exception {
        int total = 0;
        while (total < maxLen) {
            int r = in.read(buffer, offset + total, maxLen - total);
            if (r == -1) break;
            total += r;
        }
        return total;
    }

    private void emitProgress(String op, String id, String name, long done, long total, long[] lastEmitRef, boolean force) {
        if (!hasListeners("largeFileProgress")) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && (now - lastEmitRef[0]) < PROGRESS_THROTTLE_MS) {
            return;
        }
        lastEmitRef[0] = now;
        int percent = 0;
        if (total > 0) {
            percent = (int) Math.min(100L, Math.round((done * 100.0) / total));
        }
        JSObject payload = new JSObject();
        payload.put("op", op);
        payload.put("id", id);
        payload.put("name", name != null ? name : "");
        payload.put("bytesDone", done);
        payload.put("bytesTotal", total);
        payload.put("percent", percent);
        notifyListeners("largeFileProgress", payload);
    }

    private JSObject queryUriMetadata(Uri uri) {
        JSObject meta = new JSObject();
        ContentResolver resolver = getContext().getContentResolver();
        String displayName = "archivo_" + System.currentTimeMillis();
        long size = -1L;
        String mimeType = resolver.getType(uri);
        if (mimeType == null || mimeType.trim().isEmpty()) {
            mimeType = "application/octet-stream";
        }
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE }, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    String n = cursor.getString(nameIdx);
                    if (n != null && !n.trim().isEmpty()) {
                        displayName = n.trim();
                    }
                }
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignored) {}
            }
        }
        meta.put("name", displayName);
        meta.put("size", size);
        meta.put("mimeType", mimeType);

        boolean canDelete = false;
        Cursor flagCursor = null;
        try {
            if (DocumentsContract.isDocumentUri(getContext(), uri)) {
                flagCursor = resolver.query(uri, new String[] { DocumentsContract.Document.COLUMN_FLAGS }, null, null, null);
                if (flagCursor != null && flagCursor.moveToFirst()) {
                    int flagIdx = flagCursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS);
                    if (flagIdx >= 0 && !flagCursor.isNull(flagIdx)) {
                        int flags = flagCursor.getInt(flagIdx);
                        canDelete = (flags & DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0;
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (flagCursor != null) {
                try {
                    flagCursor.close();
                } catch (Exception ignored) {}
            }
        }
        meta.put("canDeleteOriginal", canDelete);
        return meta;
    }

    @PluginMethod
    public void pickAndEncryptFile(PluginCall call) {
        String keyBase64 = call.getString("keyBase64");
        if (keyBase64 == null || keyBase64.trim().isEmpty()) {
            call.reject("No se pudo obtener la clave maestra de la bóveda.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        startActivityForResult(call, intent, "handlePickAndEncryptResult");
    }

    @ActivityCallback
    private void handlePickAndEncryptResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("CANCELLED");
            return;
        }

        final Uri srcUri = result.getData().getData();
        final String keyBase64 = call.getString("keyBase64");
        final String album = call.getString("album", "General");
        final String category = call.getString("category", "other");

        executor.execute(() -> {
            File partFile = null;
            try {
                SecretKeySpec secretKey = decodeKey(keyBase64);
                JSObject uriMeta = queryUriMetadata(srcUri);
                String originalName = uriMeta.getString("name", "archivo");
                long knownSize = uriMeta.optLong("size", -1L);
                String mimeType = uriMeta.getString("mimeType", "application/octet-stream");
                boolean canDeleteOriginal = uriMeta.optBoolean("canDeleteOriginal", false);

                long now = System.currentTimeMillis();
                String itemId = "large_" + now + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                String nativeFileName = itemId + BACKUP_EXT;

                File storageDir = getStorageDir();
                File destFile = new File(storageDir, nativeFileName);
                partFile = new File(storageDir, nativeFileName + ".part");

                byte[] baseNonce = new byte[NONCE_LEN];
                secureRandom.nextBytes(baseNonce);

                JSONObject metaJson = new JSONObject();
                metaJson.put("id", itemId);
                metaJson.put("name", originalName);
                metaJson.put("mimeType", mimeType);
                metaJson.put("size", Math.max(0L, knownSize));
                metaJson.put("timestamp", now);
                metaJson.put("album", album != null && !album.trim().isEmpty() ? album.trim() : "General");
                metaJson.put("category", category != null && !category.trim().isEmpty() ? category.trim() : "other");

                byte[] metaBytes = metaJson.toString().getBytes(StandardCharsets.UTF_8);
                Cipher metaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                metaCipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(baseNonce, 0L)));
                metaCipher.updateAAD(META_AAD);
                byte[] encryptedMeta = metaCipher.doFinal(metaBytes);

                long bytesDone = 0L;
                long chunkIndex = 1L;
                long[] lastEmitRef = new long[] { 0L };
                emitProgress("encrypt", itemId, originalName, 0L, Math.max(0L, knownSize), lastEmitRef, true);

                ContentResolver resolver = getContext().getContentResolver();
                try (InputStream rawIn = resolver.openInputStream(srcUri);
                     BufferedInputStream in = rawIn != null ? new BufferedInputStream(rawIn, DEFAULT_CHUNK_SIZE) : null;
                     DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(partFile), DEFAULT_CHUNK_SIZE))) {
                    if (in == null) {
                        throw new Exception("No se pudo abrir el archivo seleccionado.");
                    }

                    out.write(MAGIC_HEADER);
                    out.writeInt(DEFAULT_CHUNK_SIZE);
                    out.write(baseNonce);
                    out.writeInt(encryptedMeta.length);
                    out.write(encryptedMeta);

                    byte[] readBuf = new byte[DEFAULT_CHUNK_SIZE];
                    int firstByte = in.read();
                    if (firstByte == -1) {
                        // Archivo vacío (0 bytes): escribir 1 bloque final vacío autenticado
                        Cipher chunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                        chunkCipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(baseNonce, chunkIndex)));
                        chunkCipher.updateAAD(buildChunkAad(chunkIndex, true));
                        byte[] encrypted = chunkCipher.doFinal(new byte[0]);
                        out.writeInt(encrypted.length);
                        out.write(encrypted);
                    } else {
                        int carryByte = firstByte;
                        while (carryByte != -1) {
                            readBuf[0] = (byte) carryByte;
                            int rest = readUpTo(in, readBuf, 1, DEFAULT_CHUNK_SIZE - 1);
                            int chunkLen = 1 + rest;
                            int nextByte = in.read();
                            boolean isFinal = (nextByte == -1);

                            Cipher chunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                            chunkCipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(baseNonce, chunkIndex)));
                            chunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                            byte[] encrypted = chunkCipher.doFinal(readBuf, 0, chunkLen);

                            out.writeInt(encrypted.length);
                            out.write(encrypted);

                            bytesDone += chunkLen;
                            chunkIndex++;
                            carryByte = nextByte;
                            emitProgress("encrypt", itemId, originalName, bytesDone, Math.max(bytesDone, knownSize), lastEmitRef, isFinal);
                        }
                    }
                    out.flush();
                }

                if (destFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    destFile.delete();
                }
                if (!partFile.renameTo(destFile)) {
                    throw new Exception("No se pudo finalizar el guardado del archivo cifrado.");
                }
                partFile = null;

                // Guardar temporalmente el URI exacto para permitir borrar el original solo si el usuario confirma
                pendingOriginalUris.clear();
                pendingOriginalUris.put(itemId, srcUri);
                try {
                    getContext().getContentResolver().takePersistableUriPermission(
                        srcUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                } catch (Exception ignored) {}

                emitProgress("encrypt", itemId, originalName, bytesDone, bytesDone, lastEmitRef, true);

                JSObject res = new JSObject();
                res.put("id", itemId);
                res.put("fileName", nativeFileName);
                res.put("name", originalName);
                res.put("mimeType", mimeType);
                res.put("size", bytesDone);
                res.put("encryptedSize", destFile.length());
                res.put("timestamp", now);
                res.put("album", album != null && !album.trim().isEmpty() ? album.trim() : "General");
                res.put("category", category != null && !category.trim().isEmpty() ? category.trim() : "other");
                res.put("canDeleteOriginal", canDeleteOriginal);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                if (partFile != null && partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                call.reject("Memoria insuficiente al procesar el archivo.");
            } catch (Exception e) {
                if (partFile != null && partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al cifrar el archivo.");
            }
        });
    }

    @PluginMethod
    public void exportEncryptedBackup(PluginCall call) {
        String fileName = sanitizeFileName(call.getString("fileName"));
        String originalName = call.getString("originalName", "respaldo");
        String keyBase64 = call.getString("keyBase64");
        String backupPassword = call.getString("backupPassword");

        if (fileName == null) {
            call.reject("Referencia de archivo inválida.");
            return;
        }
        if (keyBase64 == null || keyBase64.trim().isEmpty()) {
            call.reject("No se pudo obtener la clave maestra de la bóveda.");
            return;
        }
        if (backupPassword == null || backupPassword.length() < 4) {
            call.reject("La contraseña del respaldo debe tener al menos 4 caracteres.");
            return;
        }
        File srcFile = new File(getStorageDir(), fileName);
        if (!srcFile.exists()) {
            call.reject("El archivo cifrado no se encontró en el almacenamiento interno.");
            return;
        }
        String suggestedName = (originalName != null && !originalName.trim().isEmpty() ? originalName.trim() : "archivo") + BACKUP_EXT;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, suggestedName);
        startActivityForResult(call, intent, "handleExportEncryptedBackupResult");
    }

    @ActivityCallback
    private void handleExportEncryptedBackupResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("CANCELLED");
            return;
        }

        final Uri destUri = result.getData().getData();
        final String fileName = sanitizeFileName(call.getString("fileName"));
        final String originalName = call.getString("originalName", "respaldo");
        final String keyBase64 = call.getString("keyBase64");
        final String backupPassword = call.getString("backupPassword");

        executor.execute(() -> {
            try {
                if (fileName == null) {
                    throw new IllegalArgumentException("Referencia de archivo inválida.");
                }
                if (backupPassword == null || backupPassword.length() < 4) {
                    throw new IllegalArgumentException("La contraseña del respaldo debe tener al menos 4 caracteres.");
                }
                SecretKeySpec vaultKey = decodeKey(keyBase64);
                File srcFile = new File(getStorageDir(), fileName);
                if (!srcFile.exists()) {
                    throw new Exception("No se encontró el archivo cifrado.");
                }
                long encTotal = srcFile.length();
                long encDone = 0L;
                long outBytes = 0L;
                long[] lastEmitRef = new long[] { 0L };
                emitProgress("export_backup", fileName, originalName, 0L, encTotal, lastEmitRef, true);

                // Derivar clave independiente PBKDF2-HMAC-SHA256 con salt único del respaldo
                byte[] backupSalt = new byte[SALT_LEN];
                secureRandom.nextBytes(backupSalt);
                SecretKeySpec backupKey = deriveKeyPbkdf2HmacSha256(backupPassword, backupSalt, DEFAULT_PBKDF2_ITERATIONS);
                byte[] outBaseNonce = new byte[NONCE_LEN];
                secureRandom.nextBytes(outBaseNonce);

                ContentResolver resolver = getContext().getContentResolver();
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(srcFile), DEFAULT_CHUNK_SIZE));
                     OutputStream rawOut = resolver.openOutputStream(destUri);
                     DataOutputStream out = rawOut != null ? new DataOutputStream(new BufferedOutputStream(rawOut, DEFAULT_CHUNK_SIZE)) : null) {
                    if (out == null) {
                        throw new Exception("No se pudo crear el archivo de respaldo en la ubicación elegida.");
                    }

                    // 1. Leer cabecera interna BVDF v1
                    byte[] magic = new byte[MAGIC_HEADER.length];
                    in.readFully(magic);
                    if (!Arrays.equals(magic, MAGIC_HEADER)) {
                        throw new Exception("Formato de archivo cifrado interno no reconocido.");
                    }
                    int chunkSize = in.readInt();
                    if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
                        throw new Exception("Tamaño de bloque inválido.");
                    }
                    byte[] inBaseNonce = new byte[NONCE_LEN];
                    in.readFully(inBaseNonce);
                    int inEncMetaLen = in.readInt();
                    if (inEncMetaLen <= 0 || inEncMetaLen > 1024 * 1024) {
                        throw new Exception("Cabecera de metadatos inválida.");
                    }
                    byte[] inEncMeta = new byte[inEncMetaLen];
                    in.readFully(inEncMeta);

                    Cipher inMetaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                    inMetaCipher.init(Cipher.DECRYPT_MODE, vaultKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(inBaseNonce, 0L)));
                    inMetaCipher.updateAAD(META_AAD);
                    byte[] metaPlain = inMetaCipher.doFinal(inEncMeta);
                    encDone = MAGIC_HEADER.length + 4L + NONCE_LEN + 4L + inEncMetaLen;

                    // 2. Escribir cabecera portátil BVDF v2 (con salt e iteraciones propias)
                    Cipher outMetaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                    outMetaCipher.init(Cipher.ENCRYPT_MODE, backupKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, 0L)));
                    outMetaCipher.updateAAD(META_AAD_V2);
                    byte[] outEncMeta = outMetaCipher.doFinal(metaPlain);

                    out.write(MAGIC_HEADER_V2);
                    out.writeInt(DEFAULT_PBKDF2_ITERATIONS);
                    out.write(backupSalt);
                    out.writeInt(chunkSize);
                    out.write(outBaseNonce);
                    out.writeInt(outEncMeta.length);
                    out.write(outEncMeta);
                    outBytes = MAGIC_HEADER_V2.length + 4L + SALT_LEN + 4L + NONCE_LEN + 4L + outEncMeta.length;

                    // 3. Re-cifrar bloque a bloque sin cargar el archivo completo en RAM
                    long chunkIndex = 1L;
                    while (true) {
                        int inCipherLen;
                        try {
                            inCipherLen = in.readInt();
                        } catch (EOFException eof) {
                            break;
                        }
                        if (inCipherLen < 16 || inCipherLen > chunkSize + 1024) {
                            throw new Exception("Bloque cifrado interno corrupto o inválido.");
                        }
                        byte[] inCipherBytes = new byte[inCipherLen];
                        in.readFully(inCipherBytes);
                        encDone += 4L + inCipherLen;
                        boolean isFinal = (encDone >= encTotal);

                        Cipher inChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                        inChunkCipher.init(Cipher.DECRYPT_MODE, vaultKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(inBaseNonce, chunkIndex)));
                        inChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                        byte[] plain = inChunkCipher.doFinal(inCipherBytes);

                        Cipher outChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                        outChunkCipher.init(Cipher.ENCRYPT_MODE, backupKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, chunkIndex)));
                        outChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                        byte[] outCipherBytes = outChunkCipher.doFinal(plain);

                        out.writeInt(outCipherBytes.length);
                        out.write(outCipherBytes);
                        outBytes += 4L + outCipherBytes.length;
                        chunkIndex++;
                        emitProgress("export_backup", fileName, originalName, encDone, encTotal, lastEmitRef, isFinal);
                    }
                    out.flush();
                }

                emitProgress("export_backup", fileName, originalName, encTotal, encTotal, lastEmitRef, true);
                JSObject res = new JSObject();
                res.put("success", true);
                res.put("exportedName", originalName + BACKUP_EXT);
                res.put("bytes", outBytes);
                res.put("formatVersion", 2);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                call.reject("Memoria insuficiente al exportar el respaldo cifrado.");
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al exportar el respaldo cifrado.");
            }
        });
    }

    @PluginMethod
    public void importEncryptedBackup(PluginCall call) {
        String keyBase64 = call.getString("keyBase64");
        if (keyBase64 == null || keyBase64.trim().isEmpty()) {
            call.reject("No se pudo obtener la clave maestra de la bóveda.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(call, intent, "handleImportEncryptedBackupResult");
    }

    @ActivityCallback
    private void handleImportEncryptedBackupResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("CANCELLED");
            return;
        }

        final Uri srcUri = result.getData().getData();
        final String keyBase64 = call.getString("keyBase64");
        final String backupPassword = call.getString("backupPassword");

        executor.execute(() -> {
            try {
                JSObject uriMeta = queryUriMetadata(srcUri);
                long totalBytes = uriMeta.optLong("size", -1L);
                String pickedName = uriMeta.getString("name", "respaldo.bovedafile");
                JSObject res = importBovedafileFromUri(srcUri, pickedName, totalBytes, keyBase64, backupPassword);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                call.reject("Memoria insuficiente al importar el respaldo cifrado.");
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al importar el respaldo cifrado.");
            }
        });
    }

    private JSObject importBovedafileFromUri(Uri srcUri, String pickedName, long totalBytes, String keyBase64, String backupPassword) throws Exception {
        File partFile = null;
        try {
            SecretKeySpec vaultKey = decodeKey(keyBase64);
            ContentResolver resolver = getContext().getContentResolver();
            String itemId;
            String originalName;
            String mimeType;
            long originalSize;
            long timestamp;
            String album;
            String category;
            String nativeFileName;
            File destFile;

                try (InputStream rawIn = resolver.openInputStream(srcUri);
                     DataInputStream in = rawIn != null ? new DataInputStream(new BufferedInputStream(rawIn, DEFAULT_CHUNK_SIZE)) : null) {
                    if (in == null) {
                        throw new Exception("No se pudo abrir el respaldo seleccionado.");
                    }

                    byte[] magic = new byte[MAGIC_HEADER.length];
                    in.readFully(magic);
                    boolean isV2 = Arrays.equals(magic, MAGIC_HEADER_V2);
                    boolean isV1 = Arrays.equals(magic, MAGIC_HEADER);
                    if (!isV2 && !isV1) {
                        throw new Exception("Este archivo no es un respaldo cifrado válido (.bovedafile).");
                    }

                    long inDone = MAGIC_HEADER.length;
                    SecretKeySpec srcKey;
                    byte[] srcMetaAad;
                    if (isV2) {
                        if (backupPassword == null || backupPassword.isEmpty()) {
                            throw new Exception("PASSWORD_REQUIRED");
                        }
                        int iterations = in.readInt();
                        if (iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
                            throw new Exception("Parámetros de seguridad del respaldo inválidos.");
                        }
                        byte[] backupSalt = new byte[SALT_LEN];
                        in.readFully(backupSalt);
                        srcKey = deriveKeyPbkdf2HmacSha256(backupPassword, backupSalt, iterations);
                        srcMetaAad = META_AAD_V2;
                        inDone += 4L + SALT_LEN;
                    } else {
                        srcKey = vaultKey;
                        srcMetaAad = META_AAD;
                    }

                    int chunkSize = in.readInt();
                    if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
                        throw new Exception("Formato de respaldo cifrado dañado.");
                    }
                    byte[] srcBaseNonce = new byte[NONCE_LEN];
                    in.readFully(srcBaseNonce);
                    int encMetaLen = in.readInt();
                    if (encMetaLen <= 0 || encMetaLen > 1024 * 1024) {
                        throw new Exception("Cabecera del respaldo cifrado inválida.");
                    }
                    byte[] encMeta = new byte[encMetaLen];
                    in.readFully(encMeta);
                    inDone += 4L + NONCE_LEN + 4L + encMetaLen;

                    byte[] metaPlain;
                    try {
                        Cipher metaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                        metaCipher.init(Cipher.DECRYPT_MODE, srcKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(srcBaseNonce, 0L)));
                        metaCipher.updateAAD(srcMetaAad);
                        metaPlain = metaCipher.doFinal(encMeta);
                    } catch (Exception authEx) {
                        if (isV2) {
                            throw new Exception("WRONG_PASSWORD");
                        }
                        throw new Exception("Este respaldo antiguo no pertenece a esta bóveda o la clave no coincide.");
                    }

                    JSONObject metaJson = new JSONObject(new String(metaPlain, StandardCharsets.UTF_8));
                    String rawId = metaJson.optString("id", "");
                    itemId = (!rawId.isEmpty() && rawId.matches("[A-Za-z0-9_-]+"))
                        ? rawId
                        : ("large_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
                    originalName = metaJson.optString("name", pickedName.replace(BACKUP_EXT, ""));
                    mimeType = metaJson.optString("mimeType", "application/octet-stream");
                    originalSize = metaJson.optLong("size", 0L);
                    timestamp = metaJson.optLong("timestamp", System.currentTimeMillis());
                    album = metaJson.optString("album", "General");
                    category = metaJson.optString("category", "other");

                    File storageDir = getStorageDir();
                    nativeFileName = itemId + BACKUP_EXT;
                    destFile = new File(storageDir, nativeFileName);
                    partFile = new File(storageDir, nativeFileName + ".part");

                    long[] lastEmitRef = new long[] { 0L };
                    emitProgress("import_backup", itemId, originalName, inDone, Math.max(inDone, totalBytes), lastEmitRef, true);

                    try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(partFile), DEFAULT_CHUNK_SIZE))) {
                        if (isV2) {
                            // Re-cifrar hacia el formato interno BVDF v1 usando la clave maestra ACTUAL de la bóveda
                            byte[] outBaseNonce = new byte[NONCE_LEN];
                            secureRandom.nextBytes(outBaseNonce);
                            Cipher outMetaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                            outMetaCipher.init(Cipher.ENCRYPT_MODE, vaultKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, 0L)));
                            outMetaCipher.updateAAD(META_AAD);
                            byte[] outEncMeta = outMetaCipher.doFinal(metaPlain);

                            out.write(MAGIC_HEADER);
                            out.writeInt(chunkSize);
                            out.write(outBaseNonce);
                            out.writeInt(outEncMeta.length);
                            out.write(outEncMeta);

                            long chunkIndex = 1L;
                            long plainTotal = 0L;
                            // Leer con 1-bloque de anticipación para determinar isFinal incluso si totalBytes == -1
                            int curCipherLen;
                            try {
                                curCipherLen = in.readInt();
                            } catch (EOFException eof) {
                                curCipherLen = -1;
                            }
                            while (curCipherLen != -1) {
                                if (curCipherLen < 16 || curCipherLen > chunkSize + 1024) {
                                    throw new Exception("Bloque del respaldo corrupto o inválido.");
                                }
                                byte[] inCipherBytes = new byte[curCipherLen];
                                in.readFully(inCipherBytes);
                                inDone += 4L + curCipherLen;

                                int nextCipherLen;
                                try {
                                    nextCipherLen = in.readInt();
                                } catch (EOFException eof) {
                                    nextCipherLen = -1;
                                }
                                boolean isFinal = (nextCipherLen == -1);

                                Cipher inChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                                inChunkCipher.init(Cipher.DECRYPT_MODE, srcKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(srcBaseNonce, chunkIndex)));
                                inChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                                byte[] plain = inChunkCipher.doFinal(inCipherBytes);
                                plainTotal += plain.length;

                                Cipher outChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                                outChunkCipher.init(Cipher.ENCRYPT_MODE, vaultKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, chunkIndex)));
                                outChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                                byte[] outCipherBytes = outChunkCipher.doFinal(plain);

                                out.writeInt(outCipherBytes.length);
                                out.write(outCipherBytes);

                                chunkIndex++;
                                curCipherLen = nextCipherLen;
                                emitProgress("import_backup", itemId, originalName, inDone, Math.max(inDone, totalBytes), lastEmitRef, isFinal);
                            }
                            if (originalSize <= 0L) {
                                originalSize = plainTotal;
                            }
                        } else {
                            // Respaldo legado BVDF v1: copiar directamente verificado con vaultKey
                            out.write(MAGIC_HEADER);
                            out.writeInt(chunkSize);
                            out.write(srcBaseNonce);
                            out.writeInt(encMetaLen);
                            out.write(encMeta);

                            byte[] buf = new byte[DEFAULT_CHUNK_SIZE];
                            int r;
                            while ((r = in.read(buf)) != -1) {
                                out.write(buf, 0, r);
                                inDone += r;
                                emitProgress("import_backup", itemId, originalName, inDone, Math.max(inDone, totalBytes), lastEmitRef, false);
                            }
                        }
                        out.flush();
                    }

                    if (destFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        destFile.delete();
                    }
                    if (!partFile.renameTo(destFile)) {
                        throw new Exception("No se pudo guardar el respaldo importado.");
                    }
                    partFile = null;
                    emitProgress("import_backup", itemId, originalName, inDone, inDone, lastEmitRef, true);
                }

                JSObject res = new JSObject();
                res.put("id", itemId);
                res.put("fileName", nativeFileName);
                res.put("name", originalName);
                res.put("mimeType", mimeType);
                res.put("size", originalSize);
                res.put("encryptedSize", destFile.length());
                res.put("timestamp", timestamp);
                res.put("album", album);
                res.put("category", category);
                return res;
        } catch (Exception e) {
            if (partFile != null && partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
            throw e;
        }
    }

    @PluginMethod
    public void decryptAndExportOriginal(PluginCall call) {
        String fileName = sanitizeFileName(call.getString("fileName"));
        String originalName = call.getString("originalName", "archivo");
        String mimeType = call.getString("mimeType", "application/octet-stream");
        String keyBase64 = call.getString("keyBase64");

        if (fileName == null) {
            call.reject("Referencia de archivo inválida.");
            return;
        }
        if (keyBase64 == null || keyBase64.trim().isEmpty()) {
            call.reject("No se pudo obtener la clave maestra de la bóveda.");
            return;
        }
        File srcFile = new File(getStorageDir(), fileName);
        if (!srcFile.exists()) {
            call.reject("El archivo cifrado no existe en el almacenamiento interno.");
            return;
        }

        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType((mimeType != null && !mimeType.trim().isEmpty()) ? mimeType.trim() : "application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, (originalName != null && !originalName.trim().isEmpty()) ? originalName.trim() : "archivo");
        startActivityForResult(call, intent, "handleDecryptAndExportResult");
    }

    @ActivityCallback
    private void handleDecryptAndExportResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("CANCELLED");
            return;
        }

        final Uri destUri = result.getData().getData();
        final String fileName = sanitizeFileName(call.getString("fileName"));
        final String originalName = call.getString("originalName", "archivo");
        final String keyBase64 = call.getString("keyBase64");

        executor.execute(() -> {
            try {
                if (fileName == null) {
                    throw new IllegalArgumentException("Referencia de archivo inválida.");
                }
                SecretKeySpec secretKey = decodeKey(keyBase64);
                File srcFile = new File(getStorageDir(), fileName);
                if (!srcFile.exists()) {
                    throw new Exception("No se encontró el archivo cifrado en el almacenamiento interno.");
                }

                long encTotal = srcFile.length();
                long encDone = 0L;
                long plainDone = 0L;
                long[] lastEmitRef = new long[] { 0L };

                ContentResolver resolver = getContext().getContentResolver();
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(srcFile), DEFAULT_CHUNK_SIZE));
                     OutputStream rawOut = resolver.openOutputStream(destUri);
                     OutputStream out = rawOut != null ? new BufferedOutputStream(rawOut, DEFAULT_CHUNK_SIZE) : null) {
                    if (out == null) {
                        throw new Exception("No se pudo crear el archivo de destino.");
                    }

                    byte[] magic = new byte[MAGIC_HEADER.length];
                    in.readFully(magic);
                    if (!Arrays.equals(magic, MAGIC_HEADER)) {
                        throw new Exception("Formato de archivo cifrado no reconocido.");
                    }
                    int chunkSize = in.readInt();
                    if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
                        throw new Exception("Tamaño de bloque inválido.");
                    }
                    byte[] baseNonce = new byte[NONCE_LEN];
                    in.readFully(baseNonce);
                    int encMetaLen = in.readInt();
                    if (encMetaLen <= 0 || encMetaLen > 1024 * 1024) {
                        throw new Exception("Cabecera de metadatos inválida.");
                    }
                    byte[] encMeta = new byte[encMetaLen];
                    in.readFully(encMeta);

                    // Verificar autenticidad de la cabecera con la clave maestra
                    Cipher metaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                    metaCipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(baseNonce, 0L)));
                    metaCipher.updateAAD(META_AAD);
                    metaCipher.doFinal(encMeta);

                    encDone = MAGIC_HEADER.length + 4L + NONCE_LEN + 4L + encMetaLen;
                    emitProgress("decrypt", fileName, originalName, encDone, encTotal, lastEmitRef, true);

                    long chunkIndex = 1L;
                    while (true) {
                        int cipherLen;
                        try {
                            cipherLen = in.readInt();
                        } catch (EOFException eof) {
                            break;
                        }
                        if (cipherLen < 16 || cipherLen > chunkSize + 1024) {
                            throw new Exception("Bloque cifrado corrupto o inválido.");
                        }
                        byte[] cipherBytes = new byte[cipherLen];
                        in.readFully(cipherBytes);
                        encDone += 4L + cipherLen;
                        boolean isFinal = (encDone >= encTotal);

                        Cipher chunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                        chunkCipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(baseNonce, chunkIndex)));
                        chunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                        byte[] plain = chunkCipher.doFinal(cipherBytes);

                        if (plain.length > 0) {
                            out.write(plain);
                            plainDone += plain.length;
                        }
                        chunkIndex++;
                        emitProgress("decrypt", fileName, originalName, encDone, encTotal, lastEmitRef, isFinal);
                    }
                    out.flush();
                }

                emitProgress("decrypt", fileName, originalName, encTotal, encTotal, lastEmitRef, true);
                JSObject res = new JSObject();
                res.put("success", true);
                res.put("exportedName", originalName);
                res.put("bytes", plainDone);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                call.reject("Memoria insuficiente al descifrar el archivo.");
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al descifrar y exportar el archivo.");
            }
        });
    }

    @PluginMethod
    public void deleteLargeFiles(PluginCall call) {
        JSArray arr = call.getArray("fileNames");
        int deleted = 0;
        if (arr != null) {
            File storageDir = getStorageDir();
            List<String> names = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                try {
                    String safe = sanitizeFileName(arr.getString(i));
                    if (safe != null) names.add(safe);
                } catch (Exception ignored) {}
            }
            for (String safe : names) {
                File f = new File(storageDir, safe);
                if (f.exists() && f.delete()) {
                    deleted++;
                }
            }
        }
        JSObject res = new JSObject();
        res.put("deleted", deleted);
        call.resolve(res);
    }

    @PluginMethod
    public void clearAllLargeFiles(PluginCall call) {
        File storageDir = getStorageDir();
        File[] files = storageDir.listFiles();
        int deleted = 0;
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.delete()) {
                    deleted++;
                }
            }
        }
        JSObject res = new JSObject();
        res.put("deleted", deleted);
        call.resolve(res);
    }

    @PluginMethod
    public void reencryptAllLargeFiles(PluginCall call) {
        final String oldKeyBase64 = call.getString("oldKeyBase64");
        final String newKeyBase64 = call.getString("newKeyBase64");
        if (oldKeyBase64 == null || oldKeyBase64.trim().isEmpty() ||
            newKeyBase64 == null || newKeyBase64.trim().isEmpty()) {
            call.reject("Faltan las claves para re-cifrar los archivos grandes.");
            return;
        }

        executor.execute(() -> {
            int reencrypted = 0;
            int failed = 0;
            int total = 0;
            try {
                SecretKeySpec oldKey = decodeKey(oldKeyBase64);
                SecretKeySpec newKey = decodeKey(newKeyBase64);
                File storageDir = getStorageDir();
                File[] files = storageDir.listFiles();
                List<File> targets = new ArrayList<>();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.getName().endsWith(BACKUP_EXT)) {
                            targets.add(f);
                        }
                    }
                }
                total = targets.size();

                for (File srcFile : targets) {
                    File partFile = new File(storageDir, srcFile.getName() + ".rekey.part");
                    try {
                        long encTotal = srcFile.length();
                        long encDone = 0L;
                        long[] lastEmitRef = new long[] { 0L };
                        String displayName = srcFile.getName();

                        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(srcFile), DEFAULT_CHUNK_SIZE));
                             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(partFile), DEFAULT_CHUNK_SIZE))) {
                            byte[] magic = new byte[MAGIC_HEADER.length];
                            in.readFully(magic);
                            if (!Arrays.equals(magic, MAGIC_HEADER)) {
                                throw new Exception("Formato interno no reconocido.");
                            }
                            int chunkSize = in.readInt();
                            if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
                                throw new Exception("Tamaño de bloque inválido.");
                            }
                            byte[] inBaseNonce = new byte[NONCE_LEN];
                            in.readFully(inBaseNonce);
                            int inEncMetaLen = in.readInt();
                            if (inEncMetaLen <= 0 || inEncMetaLen > 1024 * 1024) {
                                throw new Exception("Cabecera inválida.");
                            }
                            byte[] inEncMeta = new byte[inEncMetaLen];
                            in.readFully(inEncMeta);

                            Cipher inMetaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                            inMetaCipher.init(Cipher.DECRYPT_MODE, oldKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(inBaseNonce, 0L)));
                            inMetaCipher.updateAAD(META_AAD);
                            byte[] metaPlain = inMetaCipher.doFinal(inEncMeta);
                            encDone = MAGIC_HEADER.length + 4L + NONCE_LEN + 4L + inEncMetaLen;

                            try {
                                JSONObject metaJson = new JSONObject(new String(metaPlain, StandardCharsets.UTF_8));
                                displayName = metaJson.optString("name", srcFile.getName());
                            } catch (Exception ignored) {}

                            emitProgress("rekey", srcFile.getName(), displayName, encDone, encTotal, lastEmitRef, true);

                            byte[] outBaseNonce = new byte[NONCE_LEN];
                            secureRandom.nextBytes(outBaseNonce);
                            Cipher outMetaCipher = Cipher.getInstance("AES/GCM/NoPadding");
                            outMetaCipher.init(Cipher.ENCRYPT_MODE, newKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, 0L)));
                            outMetaCipher.updateAAD(META_AAD);
                            byte[] outEncMeta = outMetaCipher.doFinal(metaPlain);

                            out.write(MAGIC_HEADER);
                            out.writeInt(chunkSize);
                            out.write(outBaseNonce);
                            out.writeInt(outEncMeta.length);
                            out.write(outEncMeta);

                            long chunkIndex = 1L;
                            while (true) {
                                int inCipherLen;
                                try {
                                    inCipherLen = in.readInt();
                                } catch (EOFException eof) {
                                    break;
                                }
                                if (inCipherLen < 16 || inCipherLen > chunkSize + 1024) {
                                    throw new Exception("Bloque corrupto.");
                                }
                                byte[] inCipherBytes = new byte[inCipherLen];
                                in.readFully(inCipherBytes);
                                encDone += 4L + inCipherLen;
                                boolean isFinal = (encDone >= encTotal);

                                Cipher inChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                                inChunkCipher.init(Cipher.DECRYPT_MODE, oldKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(inBaseNonce, chunkIndex)));
                                inChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                                byte[] plain = inChunkCipher.doFinal(inCipherBytes);

                                Cipher outChunkCipher = Cipher.getInstance("AES/GCM/NoPadding");
                                outChunkCipher.init(Cipher.ENCRYPT_MODE, newKey, new GCMParameterSpec(GCM_TAG_BITS, deriveNonce(outBaseNonce, chunkIndex)));
                                outChunkCipher.updateAAD(buildChunkAad(chunkIndex, isFinal));
                                byte[] outCipherBytes = outChunkCipher.doFinal(plain);

                                out.writeInt(outCipherBytes.length);
                                out.write(outCipherBytes);
                                chunkIndex++;
                                emitProgress("rekey", srcFile.getName(), displayName, encDone, encTotal, lastEmitRef, isFinal);
                            }
                            out.flush();
                        }

                        if (!partFile.renameTo(srcFile)) {
                            // En algunos FS renameTo falla si destino existe; hacer respaldo temporal
                            File oldTmp = new File(storageDir, srcFile.getName() + ".old.tmp");
                            if (oldTmp.exists()) {
                                //noinspection ResultOfMethodCallIgnored
                                oldTmp.delete();
                            }
                            if (srcFile.renameTo(oldTmp)) {
                                if (partFile.renameTo(srcFile)) {
                                    //noinspection ResultOfMethodCallIgnored
                                    oldTmp.delete();
                                } else {
                                    // Restaurar original si falla
                                    //noinspection ResultOfMethodCallIgnored
                                    oldTmp.renameTo(srcFile);
                                    throw new Exception("No se pudo reemplazar el archivo re-cifrado.");
                                }
                            } else {
                                throw new Exception("No se pudo reemplazar el archivo re-cifrado.");
                            }
                        }
                        reencrypted++;
                    } catch (Throwable fileErr) {
                        failed++;
                        if (partFile.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            partFile.delete();
                        }
                    }
                }

                JSObject res = new JSObject();
                res.put("reencrypted", reencrypted);
                res.put("failed", failed);
                res.put("total", total);
                call.resolve(res);
            } catch (Throwable e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al re-cifrar los archivos grandes.");
            }
        });
    }

    @PluginMethod
    public void deleteOriginalPickedFile(PluginCall call) {
        final String id = call.getString("id");
        if (id == null || id.trim().isEmpty()) {
            JSObject res = new JSObject();
            res.put("deleted", false);
            res.put("reason", "MISSING_ID");
            call.resolve(res);
            return;
        }
        final Uri targetUri = pendingOriginalUris.remove(id.trim());
        if (targetUri == null) {
            JSObject res = new JSObject();
            res.put("deleted", false);
            res.put("reason", "URI_NOT_FOUND");
            call.resolve(res);
            return;
        }
        executor.execute(() -> {
            boolean deleted = false;
            String reason = "PROVIDER_DENIED";
            try {
                ContentResolver resolver = getContext().getContentResolver();
                if (DocumentsContract.isDocumentUri(getContext(), targetUri)) {
                    try {
                        deleted = DocumentsContract.deleteDocument(resolver, targetUri);
                    } catch (Throwable docErr) {
                        deleted = false;
                    }
                }
                if (!deleted) {
                    try {
                        int rows = resolver.delete(targetUri, null, null);
                        deleted = rows > 0;
                    } catch (Throwable delErr) {
                        deleted = false;
                    }
                }
                if (deleted) {
                    reason = "OK";
                }
                try {
                    resolver.releasePersistableUriPermission(
                        targetUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                } catch (Exception ignored) {}
            } catch (Throwable e) {
                deleted = false;
                reason = "PROVIDER_DENIED";
            }
            JSObject res = new JSObject();
            res.put("deleted", deleted);
            res.put("reason", reason);
            call.resolve(res);
        });
    }

    @PluginMethod
    public void clearPendingOriginalUri(PluginCall call) {
        String id = call.getString("id");
        if (id != null && !id.trim().isEmpty()) {
            Uri removed = pendingOriginalUris.remove(id.trim());
            if (removed != null) {
                try {
                    getContext().getContentResolver().releasePersistableUriPermission(
                        removed,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                } catch (Exception ignored) {}
            }
        }
        JSObject res = new JSObject();
        res.put("cleared", true);
        call.resolve(res);
    }

    private Uri queryMediaStoreByPathOrName(ContentResolver resolver, Uri collection, String filePath, String displayName, long size) {
        if (collection == null) return null;
        if (filePath != null && !filePath.trim().isEmpty()) {
            Cursor c = null;
            try {
                c = resolver.query(
                    collection,
                    new String[] { MediaStore.MediaColumns._ID },
                    MediaStore.MediaColumns.DATA + " = ?",
                    new String[] { filePath },
                    MediaStore.MediaColumns._ID + " DESC"
                );
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    return ContentUris.withAppendedId(collection, id);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
            }
        }
        if (displayName != null && !displayName.trim().isEmpty() && size > 0L) {
            Cursor c = null;
            try {
                c = resolver.query(
                    collection,
                    new String[] { MediaStore.MediaColumns._ID },
                    MediaStore.MediaColumns.DISPLAY_NAME + " = ? AND " + MediaStore.MediaColumns.SIZE + " = ?",
                    new String[] { displayName, String.valueOf(size) },
                    MediaStore.MediaColumns._ID + " DESC"
                );
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    return ContentUris.withAppendedId(collection, id);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
            }
        }
        if (displayName != null && !displayName.trim().isEmpty()) {
            Cursor c = null;
            try {
                c = resolver.query(
                    collection,
                    new String[] { MediaStore.MediaColumns._ID },
                    MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
                    new String[] { displayName },
                    MediaStore.MediaColumns._ID + " DESC"
                );
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    return ContentUris.withAppendedId(collection, id);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private Uri resolveToMediaStoreUri(Context context, ContentResolver resolver, Uri rawUri, String displayName, long size) {
        if (rawUri == null) return null;

        // 1. API oficial de Android 10+ para traducir URIs de DocumentsUI / Downloads / Picker a MediaStore
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Uri converted = MediaStore.getMediaUri(context, rawUri);
                if (converted != null) {
                    return converted;
                }
            } catch (Throwable ignored) {}
        }

        String filePath = null;
        String authority = rawUri.getAuthority() != null ? rawUri.getAuthority() : "";

        // 2. DocumentUri (DownloadsProvider, MediaDocumentsProvider, ExternalStorageProvider)
        try {
            if (DocumentsContract.isDocumentUri(context, rawUri)) {
                String docId = DocumentsContract.getDocumentId(rawUri);
                if (docId != null) {
                    if (docId.startsWith("raw:")) {
                        filePath = docId.substring(4);
                    } else if ("com.android.providers.downloads.documents".equals(authority)) {
                        String idPart = docId.contains(":") ? docId.substring(docId.lastIndexOf(':') + 1) : docId;
                        if (idPart.matches("\\d+") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, Long.parseLong(idPart));
                        }
                    } else if ("com.android.providers.media.documents".equals(authority) && docId.contains(":")) {
                        String[] parts = docId.split(":");
                        if (parts.length >= 2 && parts[1].matches("\\d+")) {
                            long id = Long.parseLong(parts[1]);
                            String type = parts[0];
                            if ("image".equals(type)) {
                                return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                            } else if ("video".equals(type)) {
                                return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                            } else if ("audio".equals(type)) {
                                return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                            } else {
                                return ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id);
                            }
                        }
                    } else if ("com.android.externalstorage.documents".equals(authority) && docId.contains(":")) {
                        String[] parts = docId.split(":", 2);
                        if (parts.length == 2 && "primary".equalsIgnoreCase(parts[0])) {
                            filePath = Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + parts[1];
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        // 3. Buscar en MediaStore.Files / Downloads / colecciones multimedia
        List<Uri> collections = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            collections.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI);
        }
        collections.add(MediaStore.Files.getContentUri("external"));
        collections.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
        collections.add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        collections.add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI);

        for (Uri col : collections) {
            Uri match = queryMediaStoreByPathOrName(resolver, col, filePath, displayName, size);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    /**
     * Intenta disparar el diálogo OFICIAL nativo de Android (MediaStore.createDeleteRequest:
     * "¿Deseas permitir que Mi Bóveda borre este archivo?" con Rechazar / Permitir).
     * Si el archivo no es elegible para MediaStore, devuelve requested=false para que la app
     * use el respaldo minimalista idéntico y borre por SAF.
     */
    @PluginMethod
    public void requestNativeDeleteOriginal(PluginCall call) {
        final String id = call.getString("id");
        final String filename = call.getString("filename", null);
        final Long sizeObj = call.getLong("size", -1L);
        final long size = sizeObj != null ? sizeObj : -1L;

        final Context context = getContext();
        final Activity activity = getActivity();
        if (context == null || activity == null) {
            JSObject res = new JSObject();
            res.put("requested", false);
            res.put("reason", "NO_ACTIVITY");
            call.resolve(res);
            return;
        }

        final Uri srcUri = (id != null && !id.trim().isEmpty()) ? pendingOriginalUris.get(id.trim()) : null;
        final ContentResolver resolver = context.getContentResolver();

        try {
            Uri mediaUri = resolveToMediaStoreUri(context, resolver, srcUri, filename, size);
            if (mediaUri == null) {
                JSObject res = new JSObject();
                res.put("requested", false);
                res.put("reason", "NOT_IN_MEDIASTORE");
                call.resolve(res);
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                PendingIntent pi = null;
                try {
                    pi = MediaStore.createDeleteRequest(resolver, Collections.singletonList(mediaUri));
                } catch (Throwable ex) {
                    // Fallback: intentar con MediaStore.Files si Downloads/otro fue rechazado
                    try {
                        String lastSeg = mediaUri.getLastPathSegment();
                        if (lastSeg != null && lastSeg.matches("\\d+")) {
                            Uri filesUri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), Long.parseLong(lastSeg));
                            pi = MediaStore.createDeleteRequest(resolver, Collections.singletonList(filesUri));
                        }
                    } catch (Throwable ignored) {}
                }

                if (pi != null) {
                    IntentSender sender = pi.getIntentSender();
                    try {
                        activity.startIntentSenderForResult(sender, 2002, null, 0, 0, 0, null);
                        if (id != null && !id.trim().isEmpty()) {
                            Uri removed = pendingOriginalUris.remove(id.trim());
                            if (removed != null) {
                                try {
                                    resolver.releasePersistableUriPermission(
                                        removed,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                    );
                                } catch (Exception ignored) {}
                            }
                        }
                        JSObject res = new JSObject();
                        res.put("requested", true);
                        res.put("method", "mediastore_dialog");
                        call.resolve(res);
                        return;
                    } catch (Throwable sendErr) {
                        JSObject res = new JSObject();
                        res.put("requested", false);
                        res.put("reason", "SEND_FAILED");
                        call.resolve(res);
                        return;
                    }
                }
            } else {
                // Android 10 o anterior: delete directo o RecoverableSecurityException
                try {
                    int rows = resolver.delete(mediaUri, null, null);
                    if (rows > 0) {
                        if (id != null && !id.trim().isEmpty()) {
                            pendingOriginalUris.remove(id.trim());
                        }
                        JSObject res = new JSObject();
                        res.put("requested", true);
                        res.put("deleted", true);
                        res.put("method", "direct");
                        call.resolve(res);
                        return;
                    }
                } catch (SecurityException se) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && se instanceof RecoverableSecurityException) {
                        RecoverableSecurityException rse = (RecoverableSecurityException) se;
                        IntentSender sender = rse.getUserAction().getActionIntent().getIntentSender();
                        activity.startIntentSenderForResult(sender, 2002, null, 0, 0, 0, null);
                        if (id != null && !id.trim().isEmpty()) {
                            pendingOriginalUris.remove(id.trim());
                        }
                        JSObject res = new JSObject();
                        res.put("requested", true);
                        res.put("method", "recoverable_dialog");
                        call.resolve(res);
                        return;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        JSObject res = new JSObject();
        res.put("requested", false);
        res.put("reason", "UNSUPPORTED_BY_MEDIASTORE");
        call.resolve(res);
    }

    @PluginMethod
    public void getLargeFileInfo(PluginCall call) {
        String fileName = sanitizeFileName(call.getString("fileName"));
        JSObject res = new JSObject();
        if (fileName == null) {
            res.put("exists", false);
            res.put("encryptedSize", 0L);
            call.resolve(res);
            return;
        }
        File f = new File(getStorageDir(), fileName);
        res.put("exists", f.exists());
        res.put("encryptedSize", f.exists() ? f.length() : 0L);
        call.resolve(res);
    }

    private String sanitizeSessionKey(String raw) {
        if (raw == null) return "default";
        String s = raw.replaceAll("[^A-Za-z0-9_-]", "");
        return s.isEmpty() ? "default" : s;
    }

    private File getUnifiedJsonTempFile(String sessionKey) {
        return new File(getContext().getCacheDir(), "unified_json_" + sanitizeSessionKey(sessionKey) + ".tmp");
    }

    private File getRestoredJsonCacheFile(String sessionId) {
        return new File(getContext().getCacheDir(), "restore_json_" + sanitizeSessionKey(sessionId) + ".json");
    }

    private void skipFully(InputStream in, long bytesToSkip) throws Exception {
        long remaining = bytesToSkip;
        byte[] discard = new byte[65536];
        while (remaining > 0L) {
            long skipped = in.skip(remaining);
            if (skipped > 0L) {
                remaining -= skipped;
                continue;
            }
            int toRead = (int) Math.min(discard.length, remaining);
            int r = in.read(discard, 0, toRead);
            if (r == -1) {
                throw new EOFException("Fin inesperado del archivo de respaldo.");
            }
            remaining -= r;
        }
    }

    @PluginMethod
    public void appendUnifiedBackupJsonChunk(PluginCall call) {
        final String sessionKey = sanitizeSessionKey(call.getString("sessionKey", "default"));
        final String chunk = call.getString("chunk", "");
        final Boolean isFirstObj = call.getBoolean("isFirst", false);
        final boolean isFirst = isFirstObj != null && isFirstObj;

        executor.execute(() -> {
            try {
                File tmp = getUnifiedJsonTempFile(sessionKey);
                if (isFirst && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                if (chunk != null && !chunk.isEmpty()) {
                    int commaIdx = chunk.indexOf(",");
                    String rawChunk = commaIdx >= 0 ? chunk.substring(commaIdx + 1) : chunk;
                    byte[] decoded = Base64.decode(rawChunk, Base64.DEFAULT);
                    try (FileOutputStream fos = new FileOutputStream(tmp, true);
                         BufferedOutputStream bos = new BufferedOutputStream(fos, 262144)) {
                        bos.write(decoded);
                        bos.flush();
                    }
                }
                JSObject res = new JSObject();
                res.put("success", true);
                call.resolve(res);
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al escribir bloque temporal del respaldo.");
            }
        });
    }

    @PluginMethod
    public void finalizeUnifiedBackup(PluginCall call) {
        final String sessionKey = sanitizeSessionKey(call.getString("sessionKey", "default"));
        final String rawFilename = call.getString("filename", "Boveda_Respaldo.boveda");
        final String filename = (rawFilename != null && !rawFilename.trim().isEmpty())
            ? rawFilename.trim()
            : "Boveda_Respaldo.boveda";
        final JSArray requestedLargeFiles = call.getArray("largeFileNames");

        executor.execute(() -> {
            File jsonTmp = getUnifiedJsonTempFile(sessionKey);
            ContentResolver resolver = getContext().getContentResolver();
            Uri mediaStoreUri = null;
            File legacyDestFile = null;
            try {
                if (!jsonTmp.exists()) {
                    throw new Exception("No se encontró el contenido base del respaldo.");
                }
                long jsonLength = jsonTmp.length();

                List<File> largeFilesToPack = new ArrayList<>();
                File storageDir = getStorageDir();
                if (requestedLargeFiles != null) {
                    for (int i = 0; i < requestedLargeFiles.length(); i++) {
                        try {
                            String rawItem = requestedLargeFiles.getString(i);
                            String safeName = sanitizeFileName(rawItem);
                            if (safeName != null) {
                                File lf = new File(storageDir, safeName);
                                if (lf.exists() && lf.isFile() && lf.length() > 0L) {
                                    largeFilesToPack.add(lf);
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                } else {
                    File[] dirFiles = storageDir.listFiles();
                    if (dirFiles != null) {
                        for (File lf : dirFiles) {
                            if (lf.isFile() && lf.getName().endsWith(BACKUP_EXT) && lf.length() > 0L) {
                                largeFilesToPack.add(lf);
                            }
                        }
                    }
                }

                long totalExpectedBytes = UNIFIED_MAGIC.length + 8L + jsonLength + 4L;
                for (File lf : largeFilesToPack) {
                    byte[] nameBytes = lf.getName().getBytes(StandardCharsets.UTF_8);
                    totalExpectedBytes += 4L + nameBytes.length + 8L + lf.length();
                }

                try {
                    StatFs statFs = new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath());
                    long avail = statFs.getAvailableBytes();
                    if (avail > 0L && avail < totalExpectedBytes + (4L * 1024L * 1024L)) {
                        throw new Exception("Espacio insuficiente en el teléfono para guardar la copia de seguridad en Descargas.");
                    }
                } catch (Exception spaceEx) {
                    if (spaceEx.getMessage() != null && spaceEx.getMessage().contains("Espacio insuficiente")) {
                        throw spaceEx;
                    }
                }

                OutputStream targetOut = null;
                String savedPath = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    try {
                        mediaStoreUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    } catch (Exception e) {
                        values.remove(MediaStore.Downloads.RELATIVE_PATH);
                        mediaStoreUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    }
                    if (mediaStoreUri != null) {
                        targetOut = resolver.openOutputStream(mediaStoreUri);
                        savedPath = Environment.DIRECTORY_DOWNLOADS + "/" + filename;
                    }
                }

                if (targetOut == null) {
                    File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (downloadDir != null && !downloadDir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        downloadDir.mkdirs();
                    }
                    legacyDestFile = new File(downloadDir, filename);
                    int counter = 1;
                    while (legacyDestFile.exists()) {
                        String nameOnly = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')) : filename;
                        String ext = filename.contains(".") ? filename.substring(filename.lastIndexOf('.')) : "";
                        legacyDestFile = new File(downloadDir, nameOnly + "_" + counter + ext);
                        counter++;
                    }
                    targetOut = new FileOutputStream(legacyDestFile);
                    savedPath = legacyDestFile.getAbsolutePath();
                }

                long[] lastEmitRef = new long[] { 0L };
                long writtenBytes = 0L;
                emitProgress("unified_export", sessionKey, filename, 0L, totalExpectedBytes, lastEmitRef, true);

                try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(targetOut, DEFAULT_CHUNK_SIZE))) {
                    out.write(UNIFIED_MAGIC);
                    out.writeLong(jsonLength);
                    writtenBytes += UNIFIED_MAGIC.length + 8L;

                    byte[] buf = new byte[DEFAULT_CHUNK_SIZE];
                    try (InputStream jsonIn = new BufferedInputStream(new FileInputStream(jsonTmp), DEFAULT_CHUNK_SIZE)) {
                        int r;
                        while ((r = jsonIn.read(buf)) != -1) {
                            out.write(buf, 0, r);
                            writtenBytes += r;
                            emitProgress("unified_export", sessionKey, filename, writtenBytes, totalExpectedBytes, lastEmitRef, false);
                        }
                    }

                    out.writeInt(largeFilesToPack.size());
                    writtenBytes += 4L;

                    for (File lf : largeFilesToPack) {
                        byte[] nameBytes = lf.getName().getBytes(StandardCharsets.UTF_8);
                        out.writeInt(nameBytes.length);
                        out.write(nameBytes);
                        out.writeLong(lf.length());
                        writtenBytes += 4L + nameBytes.length + 8L;

                        try (InputStream lfIn = new BufferedInputStream(new FileInputStream(lf), DEFAULT_CHUNK_SIZE)) {
                            int r;
                            while ((r = lfIn.read(buf)) != -1) {
                                out.write(buf, 0, r);
                                writtenBytes += r;
                                emitProgress("unified_export", sessionKey, filename, writtenBytes, totalExpectedBytes, lastEmitRef, false);
                            }
                        }
                    }
                    out.flush();
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaStoreUri != null) {
                    ContentValues doneValues = new ContentValues();
                    doneValues.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(mediaStoreUri, doneValues, null, null);
                }

                emitProgress("unified_export", sessionKey, filename, totalExpectedBytes, totalExpectedBytes, lastEmitRef, true);

                JSObject res = new JSObject();
                res.put("success", true);
                res.put("filename", filename);
                res.put("path", savedPath != null ? savedPath : filename);
                res.put("bytes", writtenBytes);
                res.put("largeFilesCount", largeFilesToPack.size());
                call.resolve(res);
            } catch (Exception e) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaStoreUri != null) {
                    try {
                        resolver.delete(mediaStoreUri, null, null);
                    } catch (Exception ignored) {}
                }
                if (legacyDestFile != null && legacyDestFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    legacyDestFile.delete();
                }
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al generar copia de seguridad unificada.");
            } finally {
                if (jsonTmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    jsonTmp.delete();
                }
            }
        });
    }

    @PluginMethod
    public void pickAndInspectUnifiedBackup(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(call, intent, "handlePickUnifiedBackupResult");
    }

    @ActivityCallback
    private void handlePickUnifiedBackupResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("CANCELLED");
            return;
        }

        final Uri srcUri = result.getData().getData();
        executor.execute(() -> {
            String sessionId = UUID.randomUUID().toString().replace("-", "");
            File cachedJson = getRestoredJsonCacheFile(sessionId);
            try {
                try {
                    getContext().getContentResolver().takePersistableUriPermission(
                        srcUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    );
                } catch (Exception ignored) {}

                JSObject uriMeta = queryUriMetadata(srcUri);
                String pickedName = uriMeta.getString("name", "respaldo.boveda");
                long totalSize = uriMeta.optLong("size", -1L);
                ContentResolver resolver = getContext().getContentResolver();

                try (InputStream rawIn = resolver.openInputStream(srcUri);
                     DataInputStream in = rawIn != null ? new DataInputStream(new BufferedInputStream(rawIn, DEFAULT_CHUNK_SIZE)) : null) {
                    if (in == null) {
                        throw new Exception("No se pudo abrir el archivo de respaldo seleccionado.");
                    }

                    byte[] peek = new byte[5];
                    int peekLen = readUpTo(in, peek, 0, 5);
                    if (peekLen == 0) {
                        throw new Exception("El archivo seleccionado está vacío (0 bytes).");
                    }

                    if (peekLen == 5 && Arrays.equals(peek, UNIFIED_MAGIC)) {
                        long jsonLength = in.readLong();
                        if (jsonLength <= 0L || jsonLength > 2L * 1024L * 1024L * 1024L) {
                            throw new Exception("Cabecera JSON inválida dentro de la copia .boveda.");
                        }

                        long[] lastEmitRef = new long[] { 0L };
                        long copied = 0L;
                        byte[] buf = new byte[DEFAULT_CHUNK_SIZE];
                        try (OutputStream jsonOut = new BufferedOutputStream(new FileOutputStream(cachedJson), DEFAULT_CHUNK_SIZE)) {
                            while (copied < jsonLength) {
                                int toRead = (int) Math.min(buf.length, jsonLength - copied);
                                int r = in.read(buf, 0, toRead);
                                if (r == -1) {
                                    throw new EOFException("La copia de seguridad .boveda está incompleta o dañada.");
                                }
                                jsonOut.write(buf, 0, r);
                                copied += r;
                                emitProgress("unified_inspect", sessionId, pickedName, copied, jsonLength, lastEmitRef, false);
                            }
                            jsonOut.flush();
                        }

                        int largeCount = in.readInt();
                        if (largeCount < 0 || largeCount > 10000) {
                            throw new Exception("Índice de archivos grandes inválido en la copia .boveda.");
                        }
                        emitProgress("unified_inspect", sessionId, pickedName, jsonLength, jsonLength, lastEmitRef, true);

                        UnifiedRestoreSession session = new UnifiedRestoreSession(
                            srcUri, pickedName, totalSize, "unified_bvbk", jsonLength, largeCount
                        );
                        unifiedRestoreSessions.put(sessionId, session);

                        JSObject res = new JSObject();
                        res.put("format", "unified_bvbk");
                        res.put("sessionId", sessionId);
                        res.put("fileName", pickedName);
                        res.put("totalSize", totalSize);
                        res.put("jsonSize", jsonLength);
                        res.put("largeFilesCount", largeCount);
                        call.resolve(res);
                        return;
                    }

                    if (peekLen == 5 && (Arrays.equals(peek, MAGIC_HEADER_V2) || Arrays.equals(peek, MAGIC_HEADER))) {
                        String fmt = Arrays.equals(peek, MAGIC_HEADER_V2) ? "legacy_bovedafile_v2" : "legacy_bovedafile_v1";
                        UnifiedRestoreSession session = new UnifiedRestoreSession(
                            srcUri, pickedName, totalSize, fmt, 0L, 1
                        );
                        unifiedRestoreSessions.put(sessionId, session);

                        JSObject res = new JSObject();
                        res.put("format", fmt);
                        res.put("sessionId", sessionId);
                        res.put("fileName", pickedName);
                        res.put("totalSize", totalSize);
                        res.put("jsonSize", 0L);
                        res.put("largeFilesCount", 1);
                        call.resolve(res);
                        return;
                    }

                    // Detectar JSON (permitiendo BOM UTF-8 y espacios iniciales)
                    int firstMeaningfulIdx = 0;
                    if (peekLen >= 3 && (peek[0] & 0xFF) == 0xEF && (peek[1] & 0xFF) == 0xBB && (peek[2] & 0xFF) == 0xBF) {
                        firstMeaningfulIdx = 3;
                    }
                    while (firstMeaningfulIdx < peekLen &&
                        (peek[firstMeaningfulIdx] == ' ' || peek[firstMeaningfulIdx] == '\n' ||
                         peek[firstMeaningfulIdx] == '\r' || peek[firstMeaningfulIdx] == '\t')) {
                        firstMeaningfulIdx++;
                    }
                    if (firstMeaningfulIdx < peekLen && (peek[firstMeaningfulIdx] == '{' || peek[firstMeaningfulIdx] == '[')) {
                        long[] lastEmitRef = new long[] { 0L };
                        long totalWritten = 0L;
                        try (OutputStream jsonOut = new BufferedOutputStream(new FileOutputStream(cachedJson), DEFAULT_CHUNK_SIZE)) {
                            jsonOut.write(peek, 0, peekLen);
                            totalWritten += peekLen;
                            byte[] buf = new byte[DEFAULT_CHUNK_SIZE];
                            int r;
                            while ((r = in.read(buf)) != -1) {
                                jsonOut.write(buf, 0, r);
                                totalWritten += r;
                                if (totalSize > 0L) {
                                    emitProgress("unified_inspect", sessionId, pickedName, totalWritten, totalSize, lastEmitRef, false);
                                }
                            }
                            jsonOut.flush();
                        }
                        UnifiedRestoreSession session = new UnifiedRestoreSession(
                            srcUri, pickedName, totalWritten, "legacy_json", totalWritten, 0
                        );
                        unifiedRestoreSessions.put(sessionId, session);

                        JSObject res = new JSObject();
                        res.put("format", "legacy_json");
                        res.put("sessionId", sessionId);
                        res.put("fileName", pickedName);
                        res.put("totalSize", totalWritten);
                        res.put("jsonSize", totalWritten);
                        res.put("largeFilesCount", 0);
                        call.resolve(res);
                        return;
                    }

                    throw new Exception("El archivo seleccionado no es una copia de seguridad válida (.boveda, .json o .bovedafile).");
                }
            } catch (Exception e) {
                if (cachedJson.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cachedJson.delete();
                }
                unifiedRestoreSessions.remove(sessionId);
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al inspeccionar el archivo de respaldo.");
            }
        });
    }

    @PluginMethod
    public void readRestoredJsonChunk(PluginCall call) {
        final String sessionId = call.getString("sessionId");
        final Long offsetObj = call.getLong("offset", 0L);
        final long offset = offsetObj != null ? offsetObj : 0L;
        final Integer reqLenObj = call.getInt("length", 1024 * 1024);
        final int requestedLength = reqLenObj != null ? reqLenObj : (1024 * 1024);

        if (sessionId == null || sessionId.trim().isEmpty()) {
            call.reject("Sesión de restauración inválida.");
            return;
        }
        executor.execute(() -> {
            File cachedJson = getRestoredJsonCacheFile(sessionId);
            if (!cachedJson.exists()) {
                call.reject("El archivo temporal de respaldo ya no está disponible.");
                return;
            }
            int safeLen = Math.max(1, Math.min(requestedLength, 8 * 1024 * 1024));
            try (RandomAccessFile raf = new RandomAccessFile(cachedJson, "r")) {
                long fileLen = raf.length();
                if (offset < 0L || offset >= fileLen) {
                    JSObject empty = new JSObject();
                    empty.put("chunkBase64", "");
                    empty.put("bytesRead", 0);
                    call.resolve(empty);
                    return;
                }
                raf.seek(offset);
                int toRead = (int) Math.min(safeLen, fileLen - offset);
                byte[] buf = new byte[toRead];
                int totalRead = 0;
                while (totalRead < toRead) {
                    int r = raf.read(buf, totalRead, toRead - totalRead);
                    if (r == -1) break;
                    totalRead += r;
                }
                String b64 = Base64.encodeToString(buf, 0, totalRead, Base64.NO_WRAP);
                JSObject res = new JSObject();
                res.put("chunkBase64", b64);
                res.put("bytesRead", totalRead);
                call.resolve(res);
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al leer fragmento de respaldo.");
            }
        });
    }

    @PluginMethod
    public void restoreUnifiedLargeFiles(PluginCall call) {
        final String sessionId = call.getString("sessionId");
        if (sessionId == null || !unifiedRestoreSessions.containsKey(sessionId)) {
            call.reject("La sesión de restauración expiró. Selecciona el archivo nuevamente.");
            return;
        }
        final UnifiedRestoreSession session = unifiedRestoreSessions.get(sessionId);
        if (session == null) {
            call.reject("Sesión de restauración inválida.");
            return;
        }

        executor.execute(() -> {
            List<File> pendingParts = new ArrayList<>();
            try {
                if (!"unified_bvbk".equals(session.format) || session.largeFilesCount <= 0) {
                    JSObject res = new JSObject();
                    res.put("success", true);
                    res.put("restoredCount", 0);
                    res.put("restoredFiles", new JSArray());
                    call.resolve(res);
                    return;
                }

                ContentResolver resolver = getContext().getContentResolver();
                File storageDir = getStorageDir();
                long largePayloadEstimate = session.totalSize > (UNIFIED_MAGIC.length + 8L + session.jsonLength + 4L)
                    ? (session.totalSize - UNIFIED_MAGIC.length - 8L - session.jsonLength - 4L)
                    : 0L;

                if (largePayloadEstimate > 0L) {
                    try {
                        StatFs statFs = new StatFs(storageDir.getAbsolutePath());
                        long avail = statFs.getAvailableBytes();
                        if (avail > 0L && avail < largePayloadEstimate + (4L * 1024L * 1024L)) {
                            throw new Exception("Espacio insuficiente en el teléfono para restaurar los archivos grandes.");
                        }
                    } catch (Exception spaceEx) {
                        if (spaceEx.getMessage() != null && spaceEx.getMessage().contains("Espacio insuficiente")) {
                            throw spaceEx;
                        }
                    }
                }

                int restoredCount = 0;
                JSArray restoredNames = new JSArray();
                long[] lastEmitRef = new long[] { 0L };
                long bytesDone = 0L;
                long totalLargeBytes = Math.max(1L, largePayloadEstimate);

                try (InputStream rawIn = resolver.openInputStream(session.uri);
                     DataInputStream in = rawIn != null ? new DataInputStream(new BufferedInputStream(rawIn, DEFAULT_CHUNK_SIZE)) : null) {
                    if (in == null) {
                        throw new Exception("No se pudo leer los archivos grandes desde la copia seleccionada.");
                    }

                    byte[] magic = new byte[UNIFIED_MAGIC.length];
                    in.readFully(magic);
                    if (!Arrays.equals(magic, UNIFIED_MAGIC)) {
                        throw new Exception("Formato de copia de seguridad no válido.");
                    }
                    long jsonLength = in.readLong();
                    skipFully(in, jsonLength);
                    int count = in.readInt();

                    byte[] buf = new byte[DEFAULT_CHUNK_SIZE];
                    for (int i = 0; i < count; i++) {
                        int nameLen = in.readInt();
                        if (nameLen <= 0 || nameLen > 1024) {
                            throw new Exception("Nombre de archivo grande inválido dentro del respaldo.");
                        }
                        byte[] nameBytes = new byte[nameLen];
                        in.readFully(nameBytes);
                        String rawName = new String(nameBytes, StandardCharsets.UTF_8);
                        String safeFileName = sanitizeFileName(rawName);
                        if (safeFileName == null) {
                            throw new Exception("Nombre de archivo no seguro dentro del respaldo.");
                        }
                        long fileLen = in.readLong();
                        if (fileLen < 0L) {
                            throw new Exception("Tamaño de archivo grande inválido.");
                        }

                        File destFile = new File(storageDir, safeFileName);
                        File partFile = new File(storageDir, safeFileName + ".restore.part");
                        pendingParts.add(partFile);

                        long fileCopied = 0L;
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(partFile), DEFAULT_CHUNK_SIZE)) {
                            while (fileCopied < fileLen) {
                                int toRead = (int) Math.min(buf.length, fileLen - fileCopied);
                                int r = in.read(buf, 0, toRead);
                                if (r == -1) {
                                    throw new EOFException("El archivo grande dentro de la copia está incompleto.");
                                }
                                out.write(buf, 0, r);
                                fileCopied += r;
                                bytesDone += r;
                                emitProgress("unified_import", sessionId, safeFileName, bytesDone, totalLargeBytes, lastEmitRef, false);
                            }
                            out.flush();
                        }

                        if (destFile.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            destFile.delete();
                        }
                        if (!partFile.renameTo(destFile)) {
                            throw new Exception("No se pudo guardar el archivo grande restaurado: " + safeFileName);
                        }
                        pendingParts.remove(partFile);
                        restoredCount++;
                        restoredNames.put(safeFileName);
                    }
                    emitProgress("unified_import", sessionId, session.fileName, totalLargeBytes, totalLargeBytes, lastEmitRef, true);
                }

                JSObject res = new JSObject();
                res.put("success", true);
                res.put("restoredCount", restoredCount);
                res.put("restoredFiles", restoredNames);
                call.resolve(res);
            } catch (Exception e) {
                for (File p : pendingParts) {
                    if (p != null && p.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        p.delete();
                    }
                }
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al restaurar los archivos grandes.");
            }
        });
    }

    @PluginMethod
    public void importLegacyBovedafileFromSession(PluginCall call) {
        final String sessionId = call.getString("sessionId");
        final String keyBase64 = call.getString("keyBase64");
        final String backupPassword = call.getString("backupPassword");

        if (sessionId == null || !unifiedRestoreSessions.containsKey(sessionId)) {
            call.reject("La sesión expiró. Selecciona el archivo .bovedafile nuevamente.");
            return;
        }
        final UnifiedRestoreSession session = unifiedRestoreSessions.get(sessionId);
        if (session == null) {
            call.reject("Sesión inválida.");
            return;
        }

        executor.execute(() -> {
            try {
                JSObject res = importBovedafileFromUri(session.uri, session.fileName, session.totalSize, keyBase64, backupPassword);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                call.reject("Memoria insuficiente al importar el respaldo cifrado.");
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Error al importar el respaldo .bovedafile.");
            }
        });
    }

    @PluginMethod
    public void cleanupUnifiedRestoreSession(PluginCall call) {
        final String sessionId = call.getString("sessionId");
        executor.execute(() -> {
            if (sessionId != null && !sessionId.trim().isEmpty()) {
                unifiedRestoreSessions.remove(sessionId);
                File cachedJson = getRestoredJsonCacheFile(sessionId);
                if (cachedJson.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cachedJson.delete();
                }
            }
            JSObject res = new JSObject();
            res.put("cleaned", true);
            call.resolve(res);
        });
    }
}
