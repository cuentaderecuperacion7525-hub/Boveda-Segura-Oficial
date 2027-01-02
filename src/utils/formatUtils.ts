/**
 * Utilidades compartidas de formato de tamaño de archivos para Bóveda Segura.
 * Automático según tamaño: muestra GB cuando es >= 1 GB y MB cuando es < 1 GB.
 */

export const formatSize = (bytes?: number): string => {
  if (!bytes || bytes <= 0) return '0 MB';
  const gb = bytes / (1024 * 1024 * 1024);
  if (gb >= 1) return `${gb.toFixed(2)} GB`;
  const mb = bytes / (1024 * 1024);
  if (mb < 0.01) return '< 0.01 MB';
  if (mb < 1) return `${mb.toFixed(2)} MB`;
  return `${mb.toFixed(1)} MB`;
};

export const formatFileSize = formatSize;
