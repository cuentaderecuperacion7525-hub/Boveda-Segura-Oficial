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

export const APP_VERSION = '1.0.47';
export const CURRENT_APP_VERSION = APP_VERSION;
export const CURRENT_BUILD_NUMBER = 2047;
export const CURRENT_RELEASE_DATE = '1 de enero de 2027';

export const CURRENT_CHANGELOG: string[] = [
  'Actualizados los textos de confirmación para mover a la papelera (singular y plural con botón Mover y aviso de 30 días) y de borrado permanente (botón Eliminar con aviso de que no se puede deshacer).',
];

export const APP_VERSION_METADATA: VersionInfo = {
  version: CURRENT_APP_VERSION,
  buildNumber: CURRENT_BUILD_NUMBER,
  releaseDate: CURRENT_RELEASE_DATE,
  changelog: CURRENT_CHANGELOG,
  mandatory: false,
};

export default APP_VERSION;
