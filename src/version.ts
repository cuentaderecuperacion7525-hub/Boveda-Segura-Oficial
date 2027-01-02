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

export const APP_VERSION = '1.0.48';
export const CURRENT_APP_VERSION = APP_VERSION;
export const CURRENT_BUILD_NUMBER = 2048;
export const CURRENT_RELEASE_DATE = '1 de enero de 2027';

export const CURRENT_CHANGELOG: string[] = [
  'Menú Más rediseñado como DropdownMenu Material 3 oscuro (208 dp, #2B2930, 16 dp, filas solo texto de 48 dp y animación desde la esquina inferior derecha) sin cambiar funciones ni la barra inferior.',
];

export const APP_VERSION_METADATA: VersionInfo = {
  version: CURRENT_APP_VERSION,
  buildNumber: CURRENT_BUILD_NUMBER,
  releaseDate: CURRENT_RELEASE_DATE,
  changelog: CURRENT_CHANGELOG,
  mandatory: false,
};

export default APP_VERSION;
