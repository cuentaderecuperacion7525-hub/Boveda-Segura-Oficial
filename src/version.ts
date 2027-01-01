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

export const APP_VERSION = '1.0.41';
export const CURRENT_APP_VERSION = APP_VERSION;
export const CURRENT_BUILD_NUMBER = 2041;
export const CURRENT_RELEASE_DATE = '1 de enero de 2027';

export const CURRENT_CHANGELOG: string[] = [
  'Opción para eliminar el archivo original del teléfono después de cifrar archivos grandes en Otros archivos.',
  'Acceso directo a Archivos / Descargas si Android no permite el borrado automático en la carpeta de origen.',
];

export const APP_VERSION_METADATA: VersionInfo = {
  version: CURRENT_APP_VERSION,
  buildNumber: CURRENT_BUILD_NUMBER,
  releaseDate: CURRENT_RELEASE_DATE,
  changelog: CURRENT_CHANGELOG,
  mandatory: false,
};

export default APP_VERSION;
