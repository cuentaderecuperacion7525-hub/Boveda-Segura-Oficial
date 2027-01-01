/**
 * Información de versión instalada de la aplicación.
 * Las novedades se obtienen dinámicamente desde version.json publicado en GitHub Releases.
 */

export interface VersionInfo {
  version: string;
  buildNumber: number;
  releaseDate: string;
  changelog: string[];
  mandatory?: boolean;
}

export const APP_VERSION = '1.0.38';
export const CURRENT_APP_VERSION = APP_VERSION;
export const CURRENT_BUILD_NUMBER = 2038;
export const CURRENT_RELEASE_DATE = '1 de enero de 2027';

export const CURRENT_CHANGELOG: string[] = [
  'Estabilidad reforzada al crear y restaurar copias de seguridad: Límite de RAM por lotes (8 MB / 5 archivos) al restaurar respaldos generales para evitar cierres por memoria.',
  'Escritura nativa en segundo plano: Guardado de copias en Descargas con búfer de 128 KB y limpieza automática de archivos temporales si ocurre un error.',
  'Protección contra bloqueo automático: La bóveda no se cierra mientras se genera o restaura un respaldo general, un archivo grande (.bovedafile) o al ingresar el PIN de la copia.',
];

export const APP_VERSION_METADATA: VersionInfo = {
  version: CURRENT_APP_VERSION,
  buildNumber: CURRENT_BUILD_NUMBER,
  releaseDate: CURRENT_RELEASE_DATE,
  changelog: CURRENT_CHANGELOG,
  mandatory: false,
};

export default APP_VERSION;
