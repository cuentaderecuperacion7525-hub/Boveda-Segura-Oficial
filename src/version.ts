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

export const APP_VERSION = '1.0.52';
export const CURRENT_APP_VERSION = APP_VERSION;
export const CURRENT_BUILD_NUMBER = 2052;
export const CURRENT_RELEASE_DATE = '1 de enero de 2027';

export const CURRENT_CHANGELOG: string[] = [
  'Copia de seguridad completa (.boveda) con un solo botón que incluye archivos grandes y elementos normales.',
  'Corrección de compilación en plugin nativo Android y restauración compatible con .boveda, .json y .bovedafile.',
];

export const APP_VERSION_METADATA: VersionInfo = {
  version: CURRENT_APP_VERSION,
  buildNumber: CURRENT_BUILD_NUMBER,
  releaseDate: CURRENT_RELEASE_DATE,
  changelog: CURRENT_CHANGELOG,
  mandatory: false,
};

export default APP_VERSION;
